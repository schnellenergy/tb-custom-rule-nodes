/**
 * Copyright © 2018-2025 The Thingsboard Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.thingsboard.rule.engine.node.external;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * MANUAL TEST ONLY - not a JUnit test. Runs a range read the same way the rule node does:
 * one login for the whole job, windows read one by one, rows packed into slices.
 * Prints START / WINDOW / SLICE / COMPLETE lines so the new behaviour can be seen in the terminal.
 *
 * Usage (same arguments as RealMeterManualRunner READ-RANGE, plus optional flags):
 *   READ-RANGE host port obis fromTs toTs blockCipherKey authKey systemTitle
 *   [--clientAddress=48] [--serverAddress=1] [--standard=INDIA] [--phase=1PH|3PH]
 */
public final class RangeSessionManualRunner {

    private static final int MR_WINDOW_DAYS = 15;
    private static final int BLOCK_LOAD_WINDOW_HOURS = 12;
    private static final int SLICE_MAX_BYTES = 20000;

    public static void main(String[] args) throws Exception {
        List<String> positional = new ArrayList<>();
        int clientAddress = 48;
        int serverAddress = 1;
        String standard = "INDIA";
        String phase = null;
        for (String arg : args) {
            if (arg.startsWith("--clientAddress=")) {
                clientAddress = Integer.parseInt(arg.substring("--clientAddress=".length()));
            } else if (arg.startsWith("--serverAddress=")) {
                serverAddress = Integer.parseInt(arg.substring("--serverAddress=".length()));
            } else if (arg.startsWith("--standard=")) {
                standard = arg.substring("--standard=".length());
            } else if (arg.startsWith("--phase=")) {
                phase = arg.substring("--phase=".length());
            } else if (!arg.equalsIgnoreCase("READ-RANGE")) {
                positional.add(arg);
            }
        }
        if (positional.size() != 8) {
            System.out.println("Usage: READ-RANGE host port obis fromTs toTs blockCipherKey authKey systemTitle [flags]");
            return;
        }

        String host = positional.get(0);
        int port = Integer.parseInt(positional.get(1));
        String obis = positional.get(2);
        long fromTs = Long.parseLong(positional.get(3));
        long toTs = Long.parseLong(positional.get(4));

        DlmsRequest request = new DlmsRequest();
        request.setAction("READ-RANGE");
        request.setHost(host);
        request.setPort(port);
        request.setObis(obis);
        request.setFromTs(fromTs);
        request.setToTs(toTs);
        request.setBlockCipherKey(positional.get(5));
        request.setAuthenticationKey(positional.get(6));
        request.setSystemTitle(positional.get(7));
        request.setClientAddress(clientAddress);
        request.setServerAddress(serverAddress);
        request.setStandard(standard);
        request.setPhase(phase);
        request.setTimeout(30);

        long windowSeconds = DlmsRangePlanner.windowSecondsFor(obis, MR_WINDOW_DAYS, BLOCK_LOAD_WINDOW_HOURS);
        List<long[]> windows = DlmsRangePlanner.windows(fromTs, toTs, windowSeconds);
        long expectedRows = DlmsRangePlanner.expectedRows(obis, fromTs, toTs, phase);
        ObjectMapper mapper = new ObjectMapper();

        DlmsClientPool pool = new DlmsClientPool(1, 5000);
        DlmsExecutor executor = new DlmsExecutor(pool);
        long startTime = System.currentTimeMillis();
        int slicesSent = 0;
        long rowsSent = 0;

        System.out.println("START totalWindows=" + windows.size() + " expectedRows=" + expectedRows);
        try (DlmsExecutor.MeterSession session = executor.openSession(request)) {
            for (int w = 0; w < windows.size(); w++) {
                long[] window = windows.get(w);
                List<List<Object>> windowRows = session.readRows(obis, window[0], window[1]);
                System.out.println("WINDOW " + (w + 1) + "/" + windows.size()
                    + " from=" + window[0] + " to=" + window[1] + " rows=" + windowRows.size());
                for (List<List<Object>> slice : DlmsRangePlanner.packSlices(windowRows, SLICE_MAX_BYTES, mapper)) {
                    slicesSent++;
                    rowsSent += slice.size();
                    int bytes = mapper.writeValueAsBytes(slice).length;
                    System.out.println("  SLICE " + slicesSent + " rows=" + slice.size() + " bytes=" + bytes);
                    if (slicesSent == 1 && !slice.isEmpty()) {
                        System.out.println("  first row of first slice: " + mapper.writeValueAsString(slice.get(0)));
                    }
                }
            }
            System.out.println("COMPLETE totalWindows=" + windows.size()
                + " totalSlices=" + slicesSent + " totalRows=" + rowsSent
                + " durationMs=" + (System.currentTimeMillis() - startTime));
        } catch (Exception e) {
            System.out.println("FAILED slicesSent=" + slicesSent + " errorMessage=" + e.getMessage());
        } finally {
            pool.shutdown();
        }
    }
}
