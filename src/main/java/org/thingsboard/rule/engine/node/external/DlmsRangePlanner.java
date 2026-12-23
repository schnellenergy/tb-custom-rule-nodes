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

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;

/**
 * Pure planning rules for range reads (MR and block load), kept free of meter and
 * ThingsBoard code so they can be unit tested.
 *
 * - Windows: the date range is cut into fixed-length windows. Each window is one meter read.
 * - Expected rows: an estimate for the UI progress bar, from the date range and phase type.
 * - Slices: the rows of one window are packed into messages of at most a byte limit.
 *   Rows are never split.
 */
final class DlmsRangePlanner {

    static final String MR_OBIS = "1.0.99.2.0.255";
    static final String BLOCK_LOAD_OBIS = "1.0.99.1.0.255";

    private static final long DAY_SECONDS = 86400L;
    private static final long HOUR_SECONDS = 3600L;

    private DlmsRangePlanner() {
    }

    /**
     * Length of one window for the given profile.
     */
    static long windowSecondsFor(String obis, int mrWindowDays, int blockLoadWindowHours) {
        if (BLOCK_LOAD_OBIS.equals(obis)) {
            return blockLoadWindowHours * HOUR_SECONDS;
        }
        return mrWindowDays * DAY_SECONDS;
    }

    /**
     * Cuts [fromTs, toTs) into consecutive windows of windowSeconds. Each window is
     * {start, end} in epoch seconds. The last window ends exactly at toTs.
     */
    static List<long[]> windows(long fromTs, long toTs, long windowSeconds) {
        if (windowSeconds <= 0) {
            throw new IllegalArgumentException("window length must be positive");
        }
        if (toTs <= fromTs) {
            throw new IllegalArgumentException("toTs must be after fromTs");
        }
        List<long[]> windows = new ArrayList<>();
        for (long start = fromTs; start < toTs; start += windowSeconds) {
            windows.add(new long[]{start, Math.min(start + windowSeconds, toTs)});
        }
        return windows;
    }

    /**
     * Estimated number of rows for the range, used for the UI progress bar.
     * MR: one row per day. Block load: 1 row per hour for 1PH, 2 rows per hour for 3PH
     * (null is treated as 3PH). Partial days and hours are rounded up.
     */
    static long expectedRows(String obis, long fromTs, long toTs, String phase) {
        long seconds = toTs - fromTs;
        if (BLOCK_LOAD_OBIS.equals(obis)) {
            long perHour = "1PH".equalsIgnoreCase(phase) ? 1 : 2;
            return ceilDiv(seconds, HOUR_SECONDS) * perHour;
        }
        return ceilDiv(seconds, DAY_SECONDS);
    }

    /**
     * Packs rows into slices whose JSON size stays within maxBytes. A row is never
     * split: a row larger than maxBytes gets a slice of its own. A window with no rows
     * still yields one empty slice, so every window is accounted for.
     */
    static List<List<List<Object>>> packSlices(List<List<Object>> rows, int maxBytes, ObjectMapper mapper)
            throws JsonProcessingException {
        List<List<List<Object>>> slices = new ArrayList<>();
        if (rows.isEmpty()) {
            slices.add(new ArrayList<>());
            return slices;
        }
        List<List<Object>> current = new ArrayList<>();
        int currentBytes = 0;
        for (List<Object> row : rows) {
            int rowBytes = mapper.writeValueAsBytes(row).length + 1;
            if (!current.isEmpty() && currentBytes + rowBytes > maxBytes) {
                slices.add(current);
                current = new ArrayList<>();
                currentBytes = 0;
            }
            current.add(row);
            currentBytes += rowBytes;
        }
        slices.add(current);
        return slices;
    }

    private static long ceilDiv(long value, long divisor) {
        return (value + divisor - 1) / divisor;
    }
}
