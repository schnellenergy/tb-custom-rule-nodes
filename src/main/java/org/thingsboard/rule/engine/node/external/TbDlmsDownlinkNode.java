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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.thingsboard.rule.engine.api.*;
import org.thingsboard.rule.engine.api.util.TbNodeUtils;
import org.thingsboard.server.common.data.msg.TbNodeConnectionType;
import org.thingsboard.server.common.data.plugin.ComponentType;
import org.thingsboard.server.common.msg.TbMsg;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.*;

/**
 * DLMS Downlink Rule Node (Embedded).
 *
 * Embedded smart meter communication node running inside ThingsBoard.
 * Receives downlink commands from rule chain and executes them on smart meters.
 *
 * Architecture:
 * - RuleChain → TbDlmsDownlinkNode → DlmsExecutor (thread pool) → SmartMeter
 * - Non-blocking: Work submitted to pool, node returns immediately
 * - Callback: Response routed back to rule chain when meter responds
 *
 * Example Input Payload (from Rule Chain):
 * {
 *   "host": "192.168.1.1",
 *   "port": 4059,
 *   "action": "READ",
 *   "obis": "1.0.94.91.7.255",
 *   "classId": 3,
 *   "attribute": 2,
 *   "blockCipherKey": "D0D1D2D3D4D5D6D7D8D9DADBDCDDDEDFE",
 *   "authenticationKey": "000102030405060708090A0B0C0D0E0F",
 *   "systemTitle": "48455330000001",
 *   "timeout": 30
 * }
 *
 * Example Output Payload (on Success):
 * {
 *   "success": true,
 *   "responseCode": "0",
 *   "data": "1234567",
 *   "durationMs": 523
 * }
 */
@Slf4j
@RuleNode(
    type = ComponentType.EXTERNAL,
    name = "DLMS Request",
    configClazz = TbDlmsDownlinkNodeConfiguration.class,
    nodeDescription = "Sends downlink commands to smart meters via DLMS protocol",
    nodeDetails = "Executes DLMS operations (READ, WRITE, ACTION) with connection pooling",
    uiResources = {
        "static/rulenode/custom-nodes-config.js"
    },
    configDirective = "tbExternalNodeSendToDlmsConfig",
    icon = "settings_ethernet"
)
public class TbDlmsDownlinkNode implements TbNode {

    private TbDlmsDownlinkNodeConfiguration config;
    private DlmsClientPool connectionPool;
    private DlmsExecutor dlmsExecutor;
    private ExecutorService threadPool;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** Request IDs currently being processed. A repeat of an ID is dropped, not read again. */
    private final Set<String> activeRequests = ConcurrentHashMap.newKeySet();

    /** Meters (host:port) with a read in progress. A meter accepts one association at a time. */
    private final Set<String> busyMeters = ConcurrentHashMap.newKeySet();

    @Override
    public void init(TbContext ctx, TbNodeConfiguration configuration) throws TbNodeException {
        try {
            // Step 1: Load configuration from rule node
            this.config = TbNodeUtils.convert(configuration, TbDlmsDownlinkNodeConfiguration.class);
            log.info("TbDlmsDownlinkNode initialized: threadPoolSize={}, maxConnections={}",
                config.getThreadPoolSize(), config.getMaxConnections());

            // Step 2: Create connection pool (reuse TCP connections)
            this.connectionPool = new DlmsClientPool(
                config.getMaxConnections(),
                config.getConnectionTimeoutMs()
            );

            // Step 3: Create DLMS executor
            this.dlmsExecutor = new DlmsExecutor(connectionPool);

            // Step 4: Create thread pool for meter reads.
            // - 8 core threads: up to 8 different meters are read at the same time
            // - Queue of 10: a few requests may wait for a free thread
            // - Up to 16 threads when the queue is full (threadPoolSize * 2)
            // - AbortPolicy: when all of that is full, the request is refused with BUSY.
            //   CallerRunsPolicy is not used, because it would run a multi-minute read
            //   on the rule engine's own thread and stall every other rule.
            this.threadPool = new ThreadPoolExecutor(
                config.getThreadPoolSize(),          // Core threads
                config.getThreadPoolSize() * 2,      // Max threads
                60,                                   // Keep-alive time
                TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(10),       // Queue size
                new ThreadPoolExecutor.AbortPolicy() // Reject policy: refuse with BUSY
            );

            log.info("Thread pool created: {} core threads", config.getThreadPoolSize());

        } catch (Exception e) {
            log.error("Failed to initialize TbDlmsDownlinkNode", e);
            throw new TbNodeException(e);
        }
    }

    @Override
    public void onMsg(TbContext ctx, TbMsg msg) throws TbNodeException {
        // Step 1: Parse. A bad request is rejected before the message is acknowledged.
        DlmsRequest request;
        try {
            request = parseMessage(msg);
        } catch (Exception e) {
            log.error("Failed to parse DLMS request", e);
            ctx.tellFailure(msg, e);
            return;
        }

        // Step 2: Drop a repeat of a request that is already running.
        String requestId = resolveRequestId(msg);
        if (!activeRequests.add(requestId)) {
            log.warn("[dlms.duplicate_dropped] requestId={} host={}", requestId, request.getHost());
            ctx.ack(msg);
            return;
        }

        // Step 3: Refuse a second request for a meter that is already being read. The meter
        // accepts one association at a time, so waiting would only end in a pool timeout.
        String meterKey = request.getHost() + ":" + request.getPort();
        if (!busyMeters.add(meterKey)) {
            activeRequests.remove(requestId);
            log.warn("[dlms.meter_busy] meter={} requestId={}", meterKey, requestId);
            ctx.ack(msg);
            ctx.enqueueForTellNext(errorMessage(msg, "Meter " + meterKey + " is busy with another request, try again"),
                TbNodeConnectionType.FAILURE);
            return;
        }

        // Step 4: Acknowledge now. The queue timeout (10 s) must not cover the meter read,
        // otherwise the queue redelivers the message and starts a second read.
        ctx.ack(msg);

        // Step 5: Run the read in the background. Results go out as new messages.
        try {
            threadPool.submit(() -> {
                if (isRangeRequest(request)) {
                    runRangeRequest(ctx, msg, request, requestId, meterKey);
                } else {
                    runRequest(ctx, msg, request, requestId, meterKey);
                }
            });
        } catch (RejectedExecutionException e) {
            activeRequests.remove(requestId);
            busyMeters.remove(meterKey);
            log.error("[dlms.rejected] requestId={} host={}", requestId, request.getHost(), e);
            ctx.enqueueForTellNext(errorMessage(msg, "Node is busy, request rejected"),
                TbNodeConnectionType.FAILURE);
        }
    }

    /**
     * Runs one DLMS request on a pool thread and sends the result as a new message.
     * The original message is already acknowledged, so it is never routed here.
     */
    private void runRequest(TbContext ctx, TbMsg msg, DlmsRequest request, String requestId, String meterKey) {
        try {
            DlmsResponse response = dlmsExecutor.execute(request);
            String responseJson = objectMapper.writeValueAsString(response);
            TbMsg outMsg = msg.transform()
                .data(responseJson)
                .build();
            ctx.enqueueForTellNext(outMsg,
                response.isSuccess() ? TbNodeConnectionType.SUCCESS : TbNodeConnectionType.FAILURE);
            log.debug("DLMS {}: {} duration={}ms", response.isSuccess() ? "Success" : "Failure",
                request.getHost(), response.getDurationMs());
        } catch (Exception e) {
            log.error("DLMS execution error requestId={}", requestId, e);
            ctx.enqueueForTellNext(errorMessage(msg, e.getMessage()), TbNodeConnectionType.FAILURE);
        } finally {
            busyMeters.remove(meterKey);
            activeRequests.remove(requestId);
        }
    }

    /**
     * Identifies a request for duplicate checks. Uses the requestUUID metadata when present,
     * otherwise the message ID (which stays the same if the same message is delivered again).
     */
    private String resolveRequestId(TbMsg msg) {
        String requestUuid = msg.getMetaData().getValue("requestUUID");
        return (requestUuid != null && !requestUuid.isBlank()) ? requestUuid : msg.getId().toString();
    }

    private TbMsg errorMessage(TbMsg msg, String errorText) {
        String json = objectMapper.createObjectNode()
            .put("success", false)
            .put("errorMessage", errorText)
            .toString();
        return msg.transform().data(json).build();
    }

    private boolean isRangeRequest(DlmsRequest request) {
        return "READ-RANGE".equalsIgnoreCase(request.getAction());
    }

    /**
     * Range read (MR or block load). The date range is cut into windows, and each window
     * is read from the meter on its own. Each window's rows are sent as one or more
     * SLICE messages as soon as that window is read, so the rule chain never receives
     * the full result at once.
     *
     * Messages sent, in order: START, then SLICE for each piece of each window, then
     * COMPLETE. If a window fails, the last message is FAILED with the slices already sent.
     */
    private void runRangeRequest(TbContext ctx, TbMsg msg, DlmsRequest request, String requestId, String meterKey) {
        int slicesSent = 0;
        long rowsSent = 0;
        long startTime = System.currentTimeMillis();
        try {
            long windowSeconds = DlmsRangePlanner.windowSecondsFor(request.getObis(),
                config.getMrWindowDays(), config.getBlockLoadWindowHours());
            List<long[]> windows = DlmsRangePlanner.windows(request.getFromTs(), request.getToTs(), windowSeconds);
            long expectedRows = DlmsRangePlanner.expectedRows(request.getObis(),
                request.getFromTs(), request.getToTs(), request.getPhase());

            ObjectNode start = rangeEnvelope("START", requestId);
            start.put("totalWindows", windows.size());
            start.put("expectedRows", expectedRows);
            emit(ctx, msg, start, TbNodeConnectionType.SUCCESS);

            // One logged-in session for the whole job: the login happens once, not once per window
            try (DlmsExecutor.MeterSession session = dlmsExecutor.openSession(request)) {
                for (int w = 0; w < windows.size(); w++) {
                    long[] window = windows.get(w);
                    List<List<Object>> rows;
                    try {
                        rows = session.readRows(request.getObis(), window[0], window[1]);
                    } catch (Exception e) {
                        throw new IllegalStateException("window " + (w + 1) + " of " + windows.size()
                            + " failed: " + e.getMessage(), e);
                    }
                    for (List<List<Object>> slice : DlmsRangePlanner.packSlices(rows, config.getSliceMaxBytes(), objectMapper)) {
                        slicesSent++;
                        rowsSent += slice.size();
                        ObjectNode node = rangeEnvelope("SLICE", requestId);
                        node.put("sliceNumber", slicesSent);
                        node.put("windowIndex", w + 1);
                        node.put("totalWindows", windows.size());
                        node.put("windowFrom", window[0]);
                        node.put("windowTo", window[1]);
                        node.put("rowCount", slice.size());
                        node.set("rows", objectMapper.valueToTree(slice));
                        emit(ctx, msg, node, TbNodeConnectionType.SUCCESS);
                    }
                    log.debug("[dlms.window_done] requestId={} window={}/{} rows={}",
                        requestId, w + 1, windows.size(), rows.size());
                }
            }

            ObjectNode complete = rangeEnvelope("COMPLETE", requestId);
            complete.put("totalWindows", windows.size());
            complete.put("totalSlices", slicesSent);
            complete.put("totalRows", rowsSent);
            complete.put("durationMs", System.currentTimeMillis() - startTime);
            emit(ctx, msg, complete, TbNodeConnectionType.SUCCESS);

        } catch (Exception e) {
            log.error("[dlms.range_failed] requestId={} meter={} slicesSent={}", requestId, meterKey, slicesSent, e);
            ObjectNode failed = rangeEnvelope("FAILED", requestId);
            failed.put("slicesSent", slicesSent);
            failed.put("errorMessage", e.getMessage());
            emit(ctx, msg, failed, TbNodeConnectionType.FAILURE);
        } finally {
            busyMeters.remove(meterKey);
            activeRequests.remove(requestId);
        }
    }

    private ObjectNode rangeEnvelope(String kind, String requestId) {
        return objectMapper.createObjectNode()
            .put("kind", kind)
            .put("requestUUID", requestId);
    }

    private void emit(TbContext ctx, TbMsg msg, ObjectNode payload, String relation) {
        ctx.enqueueForTellNext(msg.transform().data(payload.toString()).build(), relation);
    }

    @Override
    public void destroy() {
        try {
            // Shutdown thread pool gracefully
            if (threadPool != null) {
                threadPool.shutdown();
                if (!threadPool.awaitTermination(10, TimeUnit.SECONDS)) {
                    threadPool.shutdownNow();
                }
                log.info("Thread pool shutdown complete");
            }

            // Shutdown connection pool
            if (connectionPool != null) {
                connectionPool.shutdown();
                log.info("Connection pool shutdown complete");
            }

            log.info("TbDlmsDownlinkNode destroyed");
        } catch (Exception e) {
            log.error("Error during shutdown", e);
        }
    }

    /**
     * Parse input message into DlmsRequest.
     *
     * Expected message format:
     * - Type: Can be any type (DEVICE_ATTRIBUTES_UPDATED, etc.)
     * - Originator: Device entity (device ID)
     * - Payload: JSON with DLMS parameters
     *
     * Example payload:
     * {
     *   "host": "192.168.1.100",
     *   "port": 4059,
     *   "action": "READ",
     *   "obis": "1.0.94.91.7.255",
     *   "classId": 3,
     *   "attribute": 2,
     *   "password": "12345678",
     *   "timeout": 30
     * }
     *
     * @param msg TbMsg from rule chain
     * @return DlmsRequest object
     * @throws Exception if parsing fails
     */
    private DlmsRequest parseMessage(TbMsg msg) throws Exception {
        try {
            JsonNode jsonData = objectMapper.readTree(msg.getData());
            DlmsRequest request = objectMapper.treeToValue(jsonData, DlmsRequest.class);

            // Extract host from configured key (e.g., "${tcpHost}" → get msg.tcpHost)
            if ((request.getHost() == null || request.getHost().isEmpty()) && config.getHostKey() != null) {
                String hostFieldName = config.getHostKey().replaceAll("[\\$\\{\\}]", "");
                if (jsonData.has(hostFieldName)) {
                    request.setHost(jsonData.get(hostFieldName).asText());
                }
            }

            // Extract port from configured key (e.g., "${tcpPort}" → get msg.tcpPort)
            if ((request.getPort() <= 0) && config.getPortKey() != null) {
                String portFieldName = config.getPortKey().replaceAll("[\\$\\{\\}]", "");
                if (jsonData.has(portFieldName)) {
                    request.setPort(jsonData.get(portFieldName).asInt());
                }
            }

            // Validate required fields
            if (request.getHost() == null || request.getHost().isEmpty()) {
                throw new IllegalArgumentException("'host' is required (configure hostKey in node config)");
            }
            if (request.getPort() <= 0) {
                throw new IllegalArgumentException("'port' is required (configure portKey in node config)");
            }
            if (request.getAction() == null || request.getAction().isEmpty()) {
                throw new IllegalArgumentException("'action' is required");
            }

            // Set default timeout if not provided
            if (request.getTimeout() <= 0) {
                request.setTimeout(config.getResponseTimeoutSeconds());
            }

            log.debug("Parsed request: host={} port={} action={}", request.getHost(), request.getPort(), request.getAction());
            return request;

        } catch (Exception e) {
            throw new Exception("Failed to parse DLMS request from message: " + e.getMessage(), e);
        }
    }
}
