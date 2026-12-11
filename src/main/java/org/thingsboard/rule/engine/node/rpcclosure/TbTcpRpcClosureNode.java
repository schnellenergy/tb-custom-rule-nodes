/**
 * Copyright 2018 ThingsBoard, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.thingsboard.rule.engine.node.rpcclosure;

import org.thingsboard.rule.engine.api.RuleNode;
import org.thingsboard.rule.engine.api.TbContext;
import org.thingsboard.rule.engine.api.TbNode;
import org.thingsboard.rule.engine.api.TbNodeConfiguration;
import org.thingsboard.rule.engine.api.TbNodeException;
import org.thingsboard.rule.engine.api.util.TbNodeUtils;
import org.thingsboard.server.common.data.AttributeScope;
import org.thingsboard.server.common.data.EntityType;
import org.thingsboard.server.common.data.kv.AttributeKvEntry;
import org.thingsboard.server.common.data.kv.AttributesSaveResult;
import org.thingsboard.server.common.data.kv.BaseAttributeKvEntry;
import org.thingsboard.server.common.data.kv.LongDataEntry;
import org.thingsboard.server.common.data.plugin.ComponentType;
import org.thingsboard.server.common.data.rpc.RpcError;
import org.thingsboard.server.common.msg.TbMsg;
import org.thingsboard.server.common.msg.TbMsgDataType;
import org.thingsboard.server.common.msg.TbMsgMetaData;
import org.thingsboard.server.common.msg.rpc.FromDeviceRpcResponse;
import org.thingsboard.server.queue.TbQueueCallback;
import org.thingsboard.server.queue.TbQueueMsgMetadata;

import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.google.common.cache.Cache;
import com.google.common.cache.CacheBuilder;
import com.google.common.hash.Hashing;
import com.google.common.util.concurrent.FutureCallback;
import com.google.common.util.concurrent.Futures;
import com.google.common.util.concurrent.ListenableFuture;
import lombok.extern.slf4j.Slf4j;

/**
 * Sends data to a TCP endpoint with dynamic TLS/PEM configuration from
 * metadata.
 *
 * <p>Changes for SmartLights_2.0 issues #4433 / #4434 / #4435:
 * <ul>
 *   <li><strong>RPC-derived timeouts (#4435)</strong> — when metadata key
 *       {@code rpcTimeoutMs} is present, {@code connectTimeout} and
 *       {@code readTimeout} are derived as 20 % / 75 % of the budget. Static
 *       config values are used as fallback.</li>
 *   <li><strong>Error metadata enrichment (#4433 / #4434 / #4435)</strong> —
 *       any {@link TbRpcClosureTcpException} is caught and its phase, error class, detail
 *       and target are written into the outbound message metadata before
 *       {@code tellFailure}.</li>
 *   <li><strong>cmd_id correlation (#4435)</strong> — resolved from metadata
 *       via {@code cmdIdKey}; included in both success and failure metadata.</li>
 *   <li><strong>Timing metadata on success</strong> — {@code tcpConnectMs},
 *       {@code tcpWriteMs}, {@code tcpReadMs} added to the success message.</li>
 *   <li><strong>Consecutive-failure alarm (#4433)</strong> — a per-target count of
 *       consecutive {@code CONNECT}-phase failures is tracked (durable across restarts
 *       via a {@code tcpConsecutiveConnectFailures} device attribute) and, once it
 *       reaches {@code alarmThreshold}, {@code alarm_action=RAISE} is added to the
 *       message metadata; a subsequent success emits {@code alarm_action=CLEAR}. A
 *       downstream rule chain acts on these to raise/clear a "SEMC Unreachable" alarm.</li>
 * </ul>
 *
 * Created by Kalaivanan S on 11-July-2025.
 */
@Slf4j
@RuleNode(type = ComponentType.EXTERNAL, name = "tcp based rpc closure", configClazz = TbTcpRpcClosureNodeConfiguration.class, nodeDescription = "Send message data to a TCP endpoint (same as 'tcp request') and close the pending RPC call with the device result. Payload data type can be one of TEXT, JSON or BINARY.", nodeDetails = "<span><strong>Same as the <em>tcp request</em> node, plus RPC closure:</strong> when the incoming message belongs to a one-way RPC (metadata <code>requestUUID</code>, <code>originServiceId</code> and <code>oneway</code>), the node closes that RPC call once per <code>requestUUID</code>, at the first TCP result, by sending the response straight to ThingsBoard core. No device session or gateway is needed. The caller (Swagger / dashboard) receives HTTP 200 with a JSON body: <code>{\"success\":true,\"response\":\"&lt;reply&gt;\"}</code> or <code>{\"success\":false,\"error\":{\"class\":..,\"phase\":..,\"detail\":..}}</code>. Other messages are processed as a plain TCP request.</span><br/><br/><span>Reads target host and port using templatized keys <code>${metadata_key}</code> or <code>$[message_key]</code>. The incoming message JSON must contain a <code>payload</code> field whose value is sent as the TCP payload. The response is attached to the outbound message.</span><br/><br/>"
                + "<span><strong>Connection Settings</strong></span>"
                + "<ul>"
                + "<li><code>hostKey</code> / <code>portKey</code> &ndash; Template expressions that resolve to the target host and port from metadata or message data. Defaults: <code>${tcpHost}</code> / <code>${tcpPort}</code>.</li>"
                + "<li><code>connectTimeout</code> &ndash; Fallback maximum time (ms) for the TCP handshake when <code>rpcTimeoutMs</code> is absent. Default: <code>1000 ms</code>.</li>"
                + "<li><code>readTimeout</code> &ndash; Fallback maximum idle time (ms) while reading when <code>rpcTimeoutMs</code> is absent. Default: <code>5000 ms</code>.</li>"
                + "<li><code>rpcTimeoutKey</code> &ndash; Metadata key carrying the overall RPC budget (ms). When present, connect and read timeouts are derived as 20 % / 75 % of this value. Default: <code>${rpcTimeoutMs}</code>.</li>"
                + "<li><code>useRequestTimeout</code> &ndash; When on (default), each command's read timeout is taken from that command's own RPC timeout (the time left before <code>expirationTime</code>, minus <code>timeoutMarginMs</code>, never below <code>minReadTimeoutMs</code>). The first request leaves its timeout in the metadata as <code>rpcBudgetMs</code>, so follow-up block requests get the same timeout again. <code>readTimeout</code> is then only the fallback for a message with no usable RPC timeout. Connect gets at most a third of the timeout. A <code>rpcTimeoutMs</code> value in the metadata still takes precedence.</li>"
                + "<li><code>keepAlive</code> &ndash; When <code>true</code>, sockets are kept open and reused from the pool. Default: <code>true</code>.</li>"
                + "<li><code>maxConnections</code> &ndash; Size of the connection pool per host/port pair. Default: <code>10</code>.</li>"
                + "<li><code>maxIdleMs</code> &ndash; Maximum idle time (ms) before a pooled socket is evicted. Default: <code>120000 ms</code> (2 min).</li>"
                + "</ul>"
                + "<span><strong>Command Correlation</strong></span>"
                + "<ul>"
                + "<li><code>cmdIdKey</code> &ndash; Metadata template that resolves to a command identifier. Forwarded in both success and failure metadata as <code>cmdId</code>. Default: <code>${cmdId}</code>.</li>"
                + "</ul>"
                + "<span><strong>Payload &amp; Response Types</strong></span>"
                + "<ul>"
                + "<li><code>payloadType</code> &ndash; How the <code>payload</code> field is serialized before sending: <code>TEXT</code> (UTF-8 string), <code>JSON</code> (stringified JSON), or <code>BINARY</code> (Base64-decoded bytes). Default: <code>TEXT</code>.</li>"
                + "<li><code>responseType</code> &ndash; How the response bytes are interpreted in the outbound message. Same options as <code>payloadType</code>. Default: <code>TEXT</code>.</li>"
                + "</ul>"
                + "<span><strong>Response Framing</strong> &ndash; controlled by <code>framingType</code>:</span>"
                + "<ul>"
                + "<li><code>NONE</code> (smart-timeout) &ndash; Reads until no new data arrives for <code>fragmentTimeoutMs</code> ms or the server closes the connection.</li>"
                + "<li><code>DELIMITER</code> &ndash; Reads until a specific byte sequence is found. Configure <code>delimiter</code> using escape sequences: <code>\\n</code>, <code>\\r\\n</code>, <code>\\t</code>, or hex e.g. <code>\\x00</code>. Default: <code>\\n</code>.</li>"
                + "<li><code>LENGTH_PREFIX</code> (Netty-style) &ndash; Reads a fixed-size length field from the stream, then reads exactly that many bytes.</li>"
                + "</ul>"
                + "<span><strong>Failure Metadata</strong> &ndash; on the <em>Failure</em> chain the message metadata will contain:</span>"
                + "<ul>"
                + "<li><code>tcpErrorPhase</code> &ndash; CONNECT / WRITE / READ / POOL</li>"
                + "<li><code>tcpErrorClass</code> &ndash; Java exception class name</li>"
                + "<li><code>tcpErrorDetail</code> &ndash; Human-readable error detail including target endpoint</li>"
                + "<li><code>tcpTarget</code> &ndash; host:port</li>"
                + "<li><code>cmdId</code> &ndash; Command correlation identifier</li>"
                + "</ul>"
                + "<span><strong>Consecutive-Failure Alarm</strong></span>"
                + "<ul>"
                + "<li><code>alarmThreshold</code> &ndash; Number of consecutive <code>CONNECT</code>-phase failures to the same target before the message is flagged for an alarm. Default: <code>3</code>.</li>"
                + "<li>On reaching the threshold, metadata carries <code>alarm_action=RAISE</code>; a subsequent success emits <code>alarm_action=CLEAR</code>. A downstream rule chain uses these to raise/clear an alarm.</li>"
                + "<li>The running count is persisted on the device as the <code>tcpConsecutiveConnectFailures</code> server-scope attribute, so it survives node restarts.</li>"
                + "</ul>"
                + "<span><strong>TLS Configuration</strong> (when <code>tls</code> is enabled)</span>"
                + "<ul>"
                + "<li><code>caCertificateKey</code> &ndash; Templatized key resolving to a PEM CA certificate for server trust verification.</li>"
                + "<li><code>certificateKey</code> / <code>privateKeyKey</code> &ndash; Templatized keys for the client certificate and private key (mutual TLS).</li>"
                + "<li><code>privateKeyPassphraseKey</code> &ndash; Templatized key for the private-key passphrase (if encrypted).</li>"
                + "<li><code>verifyServerCertificate</code> &ndash; Set to <code>false</code> to disable server certificate validation (insecure &ndash; testing only). Default: <code>true</code>.</li>"
                + "</ul>"
                + "<span><strong>Output:</strong> On success the node emits the TCP response as a new message on the <em>Success</em> chain. On any error the original message (with enriched metadata) is forwarded on the <em>Failure</em> chain.</span>", uiResources = {
        "static/rulenode/custom-nodes-config.js" }, configDirective = "tbExternalNodeSendToTcpConfig", icon = "call_made")
public class TbTcpRpcClosureNode implements TbNode {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TbTcpRpcClosureNodeConfiguration config;
    private String hostKey;
    private String portKey;
    private boolean tls;
    private TbTcpRpcClosureNodeConfiguration.TlsConfig tlsConfig;
    private String payloadType;
    private String responseType;

    private volatile TbRpcClosureTcpConnectionPool pool;
    private final ConcurrentMap<String, javax.net.ssl.SSLSocketFactory> sslSocketFactoryCache = new ConcurrentHashMap<>();

    // Device attribute key backing the durable copy of the per-target consecutive
    // CONNECT-failure count (see recordConnectFailure/recordConnectSuccess). Part of
    // the #4433 "count / remember / alarm" fix.
    private static final String FAILURE_COUNT_ATTRIBUTE_KEY = "tcpConsecutiveConnectFailures";
    private static final long ATTRIBUTE_HYDRATE_TIMEOUT_MS = 2000;

    // Fast in-memory cache of per-target (host:port) consecutive CONNECT-failure counts.
    // This alone would lose all counts on every restart/crash (plain JVM memory) - it is
    // backed by FAILURE_COUNT_ATTRIBUTE_KEY as the durable copy, hydrated once per target
    // per node lifetime (see getOrHydrateCounter) so a restarted node picks up exactly
    // where it left off instead of silently forgetting an already-raised alarm.
    /**
     * Request UUIDs whose RPC has already been closed by this node. Several messages can carry the
     * same requestUUID (multi-block downloads, retries); only the first one closes the RPC.
     */
    private final Cache<UUID, Boolean> closedRpcs = CacheBuilder.newBuilder()
            .maximumSize(10_000)
            .expireAfterWrite(10, TimeUnit.MINUTES)
            .build();

    /**
     * Commands this node has sent, or is sending right now, keyed by
     * {@code requestUUID | tcpRetryCount | sha256(payload)} (see {@link #commandKey}). A second delivery of the
     * same command - for example a queue redelivery of a slow message - is dropped silently instead of being
     * written to the meter again. A failed command is removed so that a genuine retry still goes through.
     */
    private volatile Cache<String, Long> recentCommands = buildRecentCommands(300_000);

    private long maxWaitMs = 20_000;

    private final ConcurrentHashMap<String, AtomicInteger> consecutiveConnectFailures = new ConcurrentHashMap<>();
    private int alarmThreshold;

    private static Cache<String, Long> buildRecentCommands(long windowMs) {
        return CacheBuilder.newBuilder()
                .maximumSize(10_000)
                .expireAfterWrite(windowMs, TimeUnit.MILLISECONDS)
                .build();
    }

    // Client factory to allow tests to inject mocks. Defaults to real client
    // constructor.
    public interface ClientFactory {
        TbRpcClosureTcpClient create(String host, int port, boolean tls, javax.net.ssl.SSLSocketFactory sslFactory,
                int connectTimeoutMs, int readTimeoutMs, boolean keepAlive);
    }

    public static volatile ClientFactory clientFactory = (host, port, tls, sslFactory, connectTimeoutMs,
            readTimeoutMs, keepAlive) -> new TbRpcClosureTcpClient(host, port, tls, sslFactory, connectTimeoutMs, readTimeoutMs, keepAlive);

    @Override
    public void init(TbContext ctx, TbNodeConfiguration configuration) throws TbNodeException {
        this.config = TbNodeUtils.convert(configuration, TbTcpRpcClosureNodeConfiguration.class);
        hostKey = config.getHostKey() != null ? config.getHostKey() : "${tcpHost}";
        portKey = config.getPortKey() != null ? config.getPortKey() : "${tcpPort}";
        this.tls = config.isTls();
        tlsConfig = config.getTlsConfig();
        payloadType = config.getPayloadType() != null ? config.getPayloadType() : "TEXT";
        responseType = config.getResponseType() != null ? config.getResponseType() : "TEXT";
        alarmThreshold = config.getAlarmThreshold() > 0 ? config.getAlarmThreshold() : 3;

        maxWaitMs = config.getMaxWaitMs() > 0 ? config.getMaxWaitMs() : 20_000;
        recentCommands = buildRecentCommands(config.getDuplicateWindowMs() > 0 ? config.getDuplicateWindowMs() : 300_000);

        int maxIdleMs = config.getMaxIdleMs() > 0 ? config.getMaxIdleMs() : 120_000;
        pool = new TbRpcClosureTcpConnectionPool(
                config.getMaxConnections(),
                config.isKeepAlive(),
                maxIdleMs);
    }

    @Override
    public void destroy() {
        if (pool != null) {
            pool.closeAll();
        }
        consecutiveConnectFailures.clear();
        recentCommands.invalidateAll();
    }

    @Override
    public void onMsg(TbContext ctx, TbMsg msg) {
        ctx.getExternalCallExecutor().execute(() -> {
            final long startedAt = System.currentTimeMillis();
            // Exactly one result (Success or Failure) may leave this node for this message.
            final AtomicBoolean resultSent = new AtomicBoolean(false);
            // Fix 1: if the caller's deadline has already passed, do not contact the meter.
            // The deadline only applies to the message that opened the RPC. Once the RPC has been closed -
            // the message carries rpcClosed=true (follow-up blocks) or this node already closed this
            // requestUUID (a redelivered copy of the original message, which never carries the flag) -
            // the deadline no longer matters and must not fail the command.
            long expirationTime = parseLongOrZero(msg.getMetaData() != null ? msg.getMetaData().getValue("expirationTime") : null);
            boolean rpcAlreadyClosed = Boolean.parseBoolean(msg.getMetaData() != null ? msg.getMetaData().getValue("rpcClosed") : null)
                    || isRpcClosedByThisNode(msg);
            if (expirationTime > 0 && System.currentTimeMillis() >= expirationTime && !rpcAlreadyClosed) {
                log.info("[tcp-rpc-closure] requestUUID={} result=SKIPPED reason=deadline_passed",
                        msg.getMetaData() != null ? msg.getMetaData().getValue("requestUUID") : null);
                closeRpcFailure(ctx, msg, "REQUEST", "Expired", "RPC deadline passed before the command was sent", startedAt);
                tellFailureOnce(resultSent, ctx, msg, new IllegalStateException("RPC deadline passed before the command was sent"));
                return;
            }
            try {
                String targetHost, portStr;
            try {
                targetHost = TbNodeUtils.processPattern(hostKey, msg);
                portStr = TbNodeUtils.processPattern(portKey, msg);
            } catch (IllegalArgumentException iae) {
                log.error("Failed to process pattern for host/port", iae);
                closeRpcFailure(ctx, msg, "REQUEST", "InvalidHostOrPort", "Failed to process pattern for host/port: " + iae.getMessage(), startedAt);
                tellFailureOnce(resultSent, ctx, msg,
                        new IllegalArgumentException("Failed to process pattern for host/port: " + iae.getMessage(), iae));
                return;
            }

            int targetPort = 0;
            try {
                targetPort = Integer.parseInt(portStr);
            } catch (Exception e) {
                log.error("Message doesn't contain a valid port: {}", portStr);
                closeRpcFailure(ctx, msg, "REQUEST", "InvalidPort", "Message doesn't contain a valid port: " + portStr, startedAt);
                tellFailureOnce(resultSent, ctx, msg, new IllegalArgumentException("Message doesn't contain a valid port: " + portStr));
                return;
            }

            // ── Resolve cmd_id (#4435) ──────────────────────────────────────────────
            String cmdIdKey = config.getCmdIdKey() != null ? config.getCmdIdKey() : "${cmdId}";
            String cmdId = null;
            try {
                String resolved = TbNodeUtils.processPattern(cmdIdKey, msg);
                // Only use the resolved value if it differs from the raw template (i.e. the key was present)
                if (resolved != null && !resolved.isEmpty() && !resolved.equals(cmdIdKey)) {
                    cmdId = resolved;
                }
            } catch (Exception ignored) {
                // cmdId is optional — absence is not an error
            }
            if (cmdId == null) {
                cmdId = (msg != null && msg.getId() != null) ? msg.getId().toString() : java.util.UUID.randomUUID().toString();
            }

            // ── Derive timeouts from rpcTimeoutMs metadata (#4435) ──────────────────
            String rpcTimeoutKey = config.getRpcTimeoutKey() != null ? config.getRpcTimeoutKey() : "${rpcTimeoutMs}";
            int connectTimeoutMs = config.getConnectTimeout() > 0 ? config.getConnectTimeout() : 1_000;
            int readTimeoutMs    = config.getReadTimeout()    > 0 ? config.getReadTimeout()    : 5_000;
            boolean rpcTimeoutFromMetadata = false;
            try {
                String rpcMsStr = TbNodeUtils.processPattern(rpcTimeoutKey, msg);
                if (rpcMsStr != null && !rpcMsStr.isEmpty() && !rpcMsStr.equals(rpcTimeoutKey)) {
                    long rpcMs = Long.parseLong(rpcMsStr);
                    if (rpcMs > 0) {
                        rpcTimeoutFromMetadata = true;
                        connectTimeoutMs = (int) (rpcMs * 0.20);
                        readTimeoutMs    = (int) (rpcMs * 0.75);
                        if (connectTimeoutMs + readTimeoutMs >= rpcMs) {
                            log.warn("[tcp-node] Timeout nesting violated: connectMs={} + readMs={} >= rpcMs={} for target={}:{}",
                                    connectTimeoutMs, readTimeoutMs, rpcMs, targetHost, targetPort);
                        } else {
                            log.debug("[tcp-node] Derived timeouts from rpcTimeoutMs={}: connectMs={} readMs={}",
                                    rpcMs, connectTimeoutMs, readTimeoutMs);
                        }
                    }
                }
            } catch (NumberFormatException nfe) {
                log.warn("[tcp-node] rpcTimeoutMs metadata value is not a valid number — using static config defaults");
            } catch (Exception ignored) {
                // Key absent from metadata: silently fall back to static config
            }

            // Each command's own RPC timeout (the one the UI sent) sets its read timeout; the configured
            // readTimeout is only the fallback. The read timeout itself is fixed after the connection is
            // obtained, from the time that is really left (see below).
            long requestBudgetMs = 0;
            if (config.isUseRequestTimeout() && !rpcTimeoutFromMetadata) {
                requestBudgetMs = resolveRequestBudgetMs(msg, expirationTime, rpcAlreadyClosed, startedAt);
                if (requestBudgetMs > 0) {
                    // Connect gets at most a third of the budget, never less than 1 s.
                    connectTimeoutMs = (int) Math.min(connectTimeoutMs, Math.max(1_000L, requestBudgetMs / 3));
                }
            }

            try {
                javax.net.ssl.SSLSocketFactory sslFactory = null;
                if (tls) {
                    String caPem = tlsConfig.getCaCertificateKey() != null
                            ? TbNodeUtils.processPattern(tlsConfig.getCaCertificateKey(), msg)
                            : null;
                    String certPem = tlsConfig.getCertificateKey() != null
                            ? TbNodeUtils.processPattern(tlsConfig.getCertificateKey(), msg)
                            : null;
                    String keyPem = tlsConfig.getPrivateKeyKey() != null
                            ? TbNodeUtils.processPattern(tlsConfig.getPrivateKeyKey(), msg)
                            : null;
                    String keyPassword = tlsConfig.getPrivateKeyPassphraseKey() != null
                            ? TbNodeUtils.processPattern(tlsConfig.getPrivateKeyPassphraseKey(), msg)
                            : null;
                    boolean verifyServerCert = tlsConfig.getVerifyServerCertificate() == null
                            || tlsConfig.getVerifyServerCertificate();

                    String cacheKey = (caPem != null ? caPem : "") + "|" +
                                      (certPem != null ? certPem : "") + "|" +
                                      (keyPem != null ? keyPem : "") + "|" +
                                      (keyPassword != null ? keyPassword : "") + "|" + verifyServerCert;
                    sslFactory = sslSocketFactoryCache.computeIfAbsent(cacheKey, k -> {
                        try {
                            return createSSLSocketFactoryFromPem(caPem, certPem, keyPem, keyPassword, verifyServerCert);
                        } catch (Exception e) {
                            throw new RuntimeException("Failed to create SSLSocketFactory", e);
                        }
                    });
                }
                TbMsgDataType pt = TbMsgDataType.valueOf(payloadType.toUpperCase());
                TbMsgDataType rt = TbMsgDataType.valueOf(responseType.toUpperCase());

                String payload = null;
                try {
                    com.fasterxml.jackson.databind.JsonNode dataNode = com.fasterxml.jackson.databind.node.NullNode
                            .getInstance();
                    if (msg.getData() != null && !msg.getData().isEmpty()) {
                        dataNode = MAPPER.readTree(msg.getData());
                    }
                    if (dataNode.has("payload")) {
                        payload = dataNode.get("payload").asText();
                    }
                } catch (Exception ex) {
                    log.error("Failed to parse message data for 'payload' key", ex);
                    closeRpcFailure(ctx, msg, "REQUEST", "InvalidPayload", "Failed to parse message data for 'payload' key: " + ex.getMessage(), startedAt);
                    tellFailureOnce(resultSent, ctx, msg, new IllegalArgumentException(
                            "Failed to parse message data for 'payload' key: " + ex.getMessage()));
                    return;
                }
                if (payload == null) {
                    log.error("No 'payload' key found in msg data");
                    closeRpcFailure(ctx, msg, "REQUEST", "NoPayload", "No 'payload' key found in msg data", startedAt);
                    tellFailureOnce(resultSent, ctx, msg, new IllegalArgumentException("No 'payload' key found in msg data"));
                    return;
                }

                final String finalCmdId = cmdId;
                final int finalConnectMs = connectTimeoutMs;
                final int finalReadMs = readTimeoutMs;
                final long finalBudgetMs = requestBudgetMs;
                final String finalTarget = targetHost + ":" + targetPort;

                // Duplicate guard: the same command delivered again (e.g. a queue redelivery of a slow
                // message) must not reach the meter a second time, must not send Success/Failure down the
                // chain and must not touch the RPC. Drop it silently; the first delivery owns the result.
                final String dedupeKey = commandKey(msg, payload);
                if (dedupeKey != null && recentCommands.asMap().putIfAbsent(dedupeKey, System.currentTimeMillis()) != null) {
                    log.info("[tcp-rpc-closure] requestUUID={} msgId={} cmdId={} target={} result=DUPLICATE_DROPPED",
                            msg.getMetaData() != null ? msg.getMetaData().getValue("requestUUID") : null,
                            msg.getId(), finalCmdId, finalTarget);
                    resultSent.set(true);
                    ctx.ack(msg);
                    return;
                }

                // Set once the command has been written and answered, so that a failure after that point
                // (for example a failed hand-off to the chain) does not make the command look unsent.
                final AtomicBoolean commandSent = new AtomicBoolean(false);

                // How long this command may wait for the meter's turn. Never longer than maxWaitMs and, while
                // the RPC is still open, never past its expirationTime.
                long waitBudgetMs = maxWaitMs;
                if (!rpcAlreadyClosed && expirationTime > 0) {
                    waitBudgetMs = Math.min(waitBudgetMs, Math.max(0L, expirationTime - System.currentTimeMillis()));
                }

                TbRpcClosureTcpClient client = null;
                try {
                    client = pool.borrowClient(targetHost, targetPort, tls, sslFactory,
                            finalConnectMs, finalReadMs, finalCmdId, waitBudgetMs);
                    client.setFramingSettings(config);
                    // The read timeout is what is left of this command's own timeout once the wait for the
                    // meter's turn and the connect are done, so the answer still beats the deadline.
                    int effectiveReadMs = finalBudgetMs > 0
                            ? resolveReadTimeoutMs(startedAt + finalBudgetMs, System.currentTimeMillis(),
                                    config.getTimeoutMarginMs(), config.getMinReadTimeoutMs())
                            : finalReadMs;
                    client.setInvocationContext(finalConnectMs, effectiveReadMs, finalCmdId);
                    String response = client.sendRequest(payload, pt, rt);
                    commandSent.set(true);

                    // Enrich success metadata with timing and correlation
                    long[] timings = client.getLastPhaseTimings();
                    TbMsgMetaData successMeta = msg.getMetaData() != null ? msg.getMetaData().copy() : new TbMsgMetaData();
                    successMeta.putValue("cmdId", finalCmdId);
                    if (isOneWayRpc(msg)) {
                        successMeta.putValue("rpcClosed", "true"); // follow-up blocks skip the deadline check
                    }
                    putRequestBudget(successMeta, finalBudgetMs);
                    if (timings != null && timings.length >= 3) {
                        if (timings[0] >= 0) successMeta.putValue("tcpConnectMs", String.valueOf(timings[0]));
                        if (timings[1] >= 0) successMeta.putValue("tcpWriteMs",   String.valueOf(timings[1]));
                        if (timings[2] >= 0) successMeta.putValue("tcpReadMs",    String.valueOf(timings[2]));
                    }
                    // #4433: a full success resets the consecutive CONNECT-failure streak
                    // and, if an alarm was plausibly raised, flags alarm_action=CLEAR.
                    recordConnectSuccess(ctx, msg, finalTarget, successMeta);

                    TbMsg responseMsg;
                    try {
                        responseMsg = msg.transform()
                                .data(response)
                                .dataType(rt)
                                .metaData(successMeta)
                                .build();
                    } catch (Exception ex) {
                        responseMsg = msg;
                    }
                    log.debug("Received TCP response for cmdId={}: {}", finalCmdId, response);

                    pool.returnClient(client, targetHost, targetPort);
                    if (dedupeKey != null) {
                        recentCommands.put(dedupeKey, System.currentTimeMillis()); // remember from completion
                    }
                    closeRpcSuccess(ctx, msg, response, startedAt);
                    tellSuccessOnce(resultSent, ctx, responseMsg);

                } catch (TbRpcClosureTcpException te) {
                    // Structured TCP error (#4433 / #4434 / #4435) —
                    // enrich metadata and forward to the Failure chain.
                    log.error("[tcp-node] {} phase={} target={} cmdId={}: {}",
                            te.getErrorClass(), te.getPhase(), te.getTarget(), finalCmdId, te.getErrorDetail(), te);
                    if (client != null) {
                        pool.discardClient(client, targetHost, targetPort);
                    }
                    // A failed command is forgotten so a genuine retry is not mistaken for a duplicate.
                    if (dedupeKey != null) {
                        recentCommands.invalidate(dedupeKey);
                    }
                    // For POOL/WAIT_TIMEOUT nothing was acquired, so there is nothing to release
                    TbMsgMetaData failMeta = msg.getMetaData() != null ? msg.getMetaData().copy() : new TbMsgMetaData();
                    failMeta.putValue("cmdId",           finalCmdId);
                    if (isOneWayRpc(msg)) {
                        failMeta.putValue("rpcClosed", "true"); // follow-up blocks skip the deadline check
                    }
                    putRequestBudget(failMeta, finalBudgetMs);
                    failMeta.putValue("tcpErrorPhase",   te.getPhase());
                    failMeta.putValue("tcpErrorClass",   te.getErrorClass());
                    failMeta.putValue("tcpErrorDetail",  te.getErrorDetail());
                    failMeta.putValue("tcpTarget",       te.getTarget() != null ? te.getTarget() : finalTarget);
                    // #4433: only a CONNECT-phase failure counts toward "unreachable" —
                    // a WRITE/READ failure means the connection itself succeeded.
                    if ("CONNECT".equals(te.getPhase())) {
                        recordConnectFailure(ctx, msg, finalTarget, failMeta);
                    }
                    TbMsg failMsg;
                    try {
                        failMsg = msg.transform().metaData(failMeta).build();
                    } catch (Exception ex) {
                        failMsg = msg;
                    }
                    closeRpcFailure(ctx, msg, te.getPhase(), te.getErrorClass(), te.getErrorDetail(), startedAt);
                    tellFailureOnce(resultSent, ctx, failMsg, te);

                } catch (Exception e) {
                    log.error("Failed to send TCP request (unclassified)", e);
                    if (client != null) {
                        pool.discardClient(client, targetHost, targetPort);
                    }
                    if (dedupeKey != null && !commandSent.get()) {
                        recentCommands.invalidate(dedupeKey);
                    }
                    TbMsgMetaData failMeta = msg.getMetaData() != null ? msg.getMetaData().copy() : new TbMsgMetaData();
                    failMeta.putValue("cmdId",           finalCmdId);
                    if (isOneWayRpc(msg)) {
                        failMeta.putValue("rpcClosed", "true"); // follow-up blocks skip the deadline check
                    }
                    putRequestBudget(failMeta, finalBudgetMs);
                    failMeta.putValue("tcpErrorPhase",   "UNKNOWN");
                    failMeta.putValue("tcpErrorClass",   e.getClass().getSimpleName());
                    failMeta.putValue("tcpErrorDetail",  e.getMessage() != null ? e.getMessage() : e.toString());
                    failMeta.putValue("tcpTarget",       finalTarget);
                    TbMsg failMsg;
                    try {
                        failMsg = msg.transform().metaData(failMeta).build();
                    } catch (Exception ex) {
                        failMsg = msg;
                    }
                    closeRpcFailure(ctx, msg, "UNKNOWN", e.getClass().getSimpleName(), e.getMessage() != null ? e.getMessage() : e.toString(), startedAt);
                    tellFailureOnce(resultSent, ctx, failMsg, new IllegalArgumentException("Failed to send TCP request: " + e.getMessage(), e));
                }
            } catch (Exception e) {
                log.error("TCP node failed to process message", e.fillInStackTrace());
                closeRpcFailure(ctx, msg, "UNKNOWN", e.getClass().getSimpleName(), String.valueOf(e.getLocalizedMessage()), startedAt);
                tellFailureOnce(resultSent, ctx, msg, new TbNodeException("Unable to process message: " + e.getLocalizedMessage()));
            }
        } catch (Throwable t) {
            log.error("Fatal error processing message in TCP node", t);
            closeRpcFailure(ctx, msg, "FATAL", t.getClass().getSimpleName(), String.valueOf(t.getMessage()), startedAt);
            tellFailureOnce(resultSent, ctx, msg, t instanceof Exception ? (Exception) t : new RuntimeException(t));
        }
    });
}

    /** Sends Success to the chain only if no result has been sent for this message yet. */
    private void tellSuccessOnce(AtomicBoolean resultSent, TbContext ctx, TbMsg msg) {
        if (resultSent.compareAndSet(false, true)) {
            ctx.tellSuccess(msg);
        } else {
            log.warn("[tcp-rpc-closure] result already sent for this message; Success suppressed");
        }
    }

    /** Sends Failure to the chain only if no result has been sent for this message yet. */
    private void tellFailureOnce(AtomicBoolean resultSent, TbContext ctx, TbMsg msg, Throwable error) {
        if (resultSent.compareAndSet(false, true)) {
            ctx.tellFailure(msg, error);
        } else {
            log.warn("[tcp-rpc-closure] result already sent for this message; Failure suppressed: {}", String.valueOf(error));
        }
    }

    /** True if this message belongs to a one-way RPC (has a requestUUID and oneway=true). */
    private static boolean isOneWayRpc(TbMsg msg) {
        TbMsgMetaData md = msg.getMetaData();
        return md != null && !isBlank(md.getValue("requestUUID")) && Boolean.parseBoolean(md.getValue("oneway"));
    }

    /** True if this node has already closed the RPC this message belongs to (same requestUUID). */
    private boolean isRpcClosedByThisNode(TbMsg msg) {
        TbMsgMetaData md = msg.getMetaData();
        String uuidStr = md != null ? md.getValue("requestUUID") : null;
        if (isBlank(uuidStr)) {
            return false;
        }
        try {
            return closedRpcs.getIfPresent(UUID.fromString(uuidStr)) != null;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Identity of one command to one meter: the request it belongs to, the chain's retry counter and the
     * payload. Two deliveries with the same key are the same command. A chain-side retry bumps
     * {@code tcpRetryCount}, so it gets a different key and is sent. Falls back to the message id when the
     * message is not part of an RPC. Returns null when no identity can be derived (no dedupe).
     */
    private static String commandKey(TbMsg msg, String payload) {
        TbMsgMetaData md = msg.getMetaData();
        String requestId = md != null ? md.getValue("requestUUID") : null;
        if (isBlank(requestId) && msg.getId() != null) {
            requestId = msg.getId().toString();
        }
        if (isBlank(requestId) || payload == null) {
            return null;
        }
        String retry = md != null ? md.getValue("tcpRetryCount") : null;
        return requestId + '|' + (isBlank(retry) ? "0" : retry.trim()) + '|'
                + Hashing.sha256().hashString(payload, StandardCharsets.UTF_8);
    }

    private static long parseLongOrZero(String value) {
        try {
            return value == null ? 0L : Long.parseLong(value);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    /** Metadata key carrying a command's own RPC timeout (ms) on to its follow-up block requests. */
    static final String RPC_BUDGET_KEY = "rpcBudgetMs";

    /**
     * The RPC timeout (ms) this command may use. For the request that opened the RPC it is the time left
     * before {@code expirationTime}. A follow-up block (the RPC is already closed, so {@code expirationTime}
     * is spent) gets the same budget again from {@code rpcBudgetMs}, which the first request left in the
     * metadata. Returns 0 when the message carries neither, so the configured timeouts are used.
     */
    static long resolveRequestBudgetMs(TbMsg msg, long expirationTime, boolean rpcAlreadyClosed, long now) {
        long carried = parseLongOrZero(msg.getMetaData() != null ? msg.getMetaData().getValue(RPC_BUDGET_KEY) : null);
        if (carried > 0) {
            return carried;
        }
        if (!rpcAlreadyClosed && expirationTime > now) {
            return expirationTime - now;
        }
        return 0;
    }

    /**
     * Read timeout (ms) for a command that must finish by {@code deadlineAt}: what is left of the time,
     * minus a margin, but never below {@code minReadMs}.
     */
    static int resolveReadTimeoutMs(long deadlineAt, long now, int marginMs, int minReadMs) {
        long left = deadlineAt - now - Math.max(0, marginMs);
        return (int) Math.max(Math.max(1, minReadMs), Math.min(left, Integer.MAX_VALUE));
    }

    private static void putRequestBudget(TbMsgMetaData meta, long budgetMs) {
        if (budgetMs > 0) {
            meta.putValue(RPC_BUDGET_KEY, String.valueOf(budgetMs));
        }
    }

    /**
     * Adds {@code rpcId} to the closing body. It is the request's {@code requestUUID}, the same value core returns
     * as {@code rpcId} for a persistent RPC, so a caller that shows the RPC id keeps getting one.
     */
    private static void putRpcId(ObjectNode body, TbMsg msg) {
        String requestUuid = msg != null && msg.getMetaData() != null ? msg.getMetaData().getValue("requestUUID") : null;
        if (!isBlank(requestUuid)) {
            body.put("rpcId", requestUuid);
        }
    }

    /** Closes the pending RPC with {@code {"success":true,"rpcId":"<requestUUID>","response":"<reply>"}}. */
    private void closeRpcSuccess(TbContext ctx, TbMsg msg, String tcpResponseJson, long startedAt) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("success", true);
        putRpcId(body, msg);
        try {
            JsonNode parsed = MAPPER.readTree(tcpResponseJson);
            body.put("response", parsed != null && parsed.has("response") ? parsed.get("response").asText() : tcpResponseJson);
        } catch (Exception e) {
            body.put("response", tcpResponseJson);
        }
        closeRpc(ctx, msg, "SUCCESS", startedAt, body.toString(), null);
    }

    /**
     * Closes the pending RPC with {@code {"success":false,"error":{"class","phase","detail"}}} and
     * an {@link RpcError} chosen by {@link #mapTcpError}, so core records the RPC call as FAILURE instead of
     * SUCCESS. The body is still sent.
     */
    private void closeRpcFailure(TbContext ctx, TbMsg msg, String phase, String errorClass, String detail, long startedAt) {
        ObjectNode body = MAPPER.createObjectNode();
        body.put("success", false);
        ObjectNode error = body.putObject("error");
        error.put("class", errorClass);
        error.put("phase", phase);
        String safeDetail = detail == null ? "" : detail.replaceAll("\\b\\d{1,3}(\\.\\d{1,3}){3}:\\d+\\b", "<meter>");
        error.put("detail", safeDetail);
        closeRpc(ctx, msg, "FAILURE:" + phase + "/" + errorClass, startedAt, body.toString(), mapTcpError(phase, errorClass));
    }

    /**
     * Picks the {@link RpcError} core records in the audit log for a TCP failure. Core writes only the enum name
     * ({@code RPC Error: <NAME>}), so this is a label, not the real cause; the cause stays in the response body
     * and on the device attributes. {@code NOT_FOUND} is never used: core reads ordinal 0 as "no error".
     * <ul>
     *   <li>CONNECT / ConnectException (refused)        -> FORBIDDEN</li>
     *   <li>CONNECT / SocketTimeoutException            -> NO_ACTIVE_CONNECTION</li>
     *   <li>READ / SocketTimeoutException               -> TIMEOUT</li>
     *   <li>reset, write failure, pre-send, anything else -> INTERNAL</li>
     * </ul>
     */
    static RpcError mapTcpError(String phase, String errorClass) {
        if ("CONNECT".equals(phase)) {
            if ("ConnectException".equals(errorClass)) {
                return RpcError.FORBIDDEN;
            }
            if ("SocketTimeoutException".equals(errorClass)) {
                return RpcError.NO_ACTIVE_CONNECTION;
            }
        }
        if ("READ".equals(phase) && "SocketTimeoutException".equals(errorClass)) {
            return RpcError.TIMEOUT;
        }
        return RpcError.INTERNAL;
    }

    /**
     * Closes the pending RPC that triggered this message, once per requestUUID, by sending the
     * response straight to ThingsBoard core ({@code ctx.getClusterService().pushNotificationToCore}).
     * The device actor and any device session (gateway) are not involved. The dashboard / Swagger
     * call receives HTTP 200 with {@code responseBody} as its JSON body.
     *
     * <p>Applies to one-way RPCs (persistent or not): the originator must be a device and the
     * metadata must carry requestUUID and originServiceId. Any other message is a plain TCP request.
     * Never throws: a failure to close must not change the TCP result.
     *
     * <p>Logging policy (keeps production logs small): the normal outcome is logged at DEBUG; INFO/WARN
     * only for a call that is <em>not</em> closed or whose close fails.
     *
     * @param tcpOutcome {@code SUCCESS} or {@code FAILURE:<phase>/<class>} - for the log line only
     * @param startedAt  epoch ms at which this message started processing - for the log line only
     * @param error      {@code null} for a TCP success; a non-null value makes core record the RPC call as FAILURE
     */
    private void closeRpc(TbContext ctx, TbMsg msg, String tcpOutcome, long startedAt, String responseBody, RpcError error) {
        String uuidStr = null;
        try {
            if (msg == null || msg.getOriginator() == null
                    || msg.getOriginator().getEntityType() != EntityType.DEVICE) {
                return;
            }
            TbMsgMetaData md = msg.getMetaData();
            if (md == null) {
                return;
            }
            uuidStr = md.getValue("requestUUID");
            if (isBlank(uuidStr)) {
                return; // not an RPC message - plain TCP request
            }
            String originServiceId = md.getValue("originServiceId");
            if (isBlank(originServiceId)) {
                log.info("[tcp-rpc-closure] requestUUID={} result=SKIPPED reason=missing_originServiceId tcp={}",
                        uuidStr, tcpOutcome);
                return;
            }
            // One-way only for now: two-way calls are not closed by this node.
            // Persistent and non-persistent one-way calls are both closed.
            if (!Boolean.parseBoolean(md.getValue("oneway"))) {
                log.info("[tcp-rpc-closure] requestUUID={} result=SKIPPED reason=two_way_not_in_scope tcp={}",
                        uuidStr, tcpOutcome);
                return;
            }
            UUID requestUUID = UUID.fromString(uuidStr);
            if (closedRpcs.asMap().putIfAbsent(requestUUID, Boolean.TRUE) != null) {
                log.debug("[tcp-rpc-closure] requestUUID={} result=SKIPPED reason=already_closed tcp={}",
                        uuidStr, tcpOutcome);
                return;
            }
            final String id = uuidStr;
            final long elapsedMs = System.currentTimeMillis() - startedAt;
            pushCloseToCore(ctx, originServiceId, requestUUID, responseBody, error, id, tcpOutcome, elapsedMs, 1);
        } catch (Throwable t) {
            log.warn("[tcp-rpc-closure] requestUUID={} result=CLOSE_FAILED tcp={} error={}", uuidStr, tcpOutcome, t.toString());
        }
    }

    /**
     * Pushes the closing result to core. If the push fails, it is retried once (Fix 4).
     * A second failure is logged; core's own timer then ends the call.
     */
    private void pushCloseToCore(TbContext ctx, String originServiceId, UUID requestUUID, String responseBody,
                                 RpcError error, String id, String tcpOutcome, long elapsedMs, int retriesLeft) {
        ctx.getClusterService().pushNotificationToCore(originServiceId,
                new FromDeviceRpcResponse(requestUUID, responseBody, error), new TbQueueCallback() {
                    @Override
                    public void onSuccess(TbQueueMsgMetadata metadata) {
                        log.debug("[tcp-rpc-closure] requestUUID={} result=QUEUED tcp={} elapsedMs={}", id, tcpOutcome, elapsedMs);
                    }

                    @Override
                    public void onFailure(Throwable t) {
                        if (retriesLeft > 0) {
                            log.warn("[tcp-rpc-closure] requestUUID={} result=PUSH_FAILED_RETRYING tcp={} error={}", id, tcpOutcome, t.toString());
                            pushCloseToCore(ctx, originServiceId, requestUUID, responseBody, error, id, tcpOutcome, elapsedMs, retriesLeft - 1);
                        } else {
                            log.warn("[tcp-rpc-closure] requestUUID={} result=CLOSE_FAILED tcp={} error={}", id, tcpOutcome, t.toString());
                        }
                    }
                });
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /**
     * Fast in-memory lookup of the per-target counter, hydrating it from the durable
     * device attribute exactly once per target per node lifetime if it isn't cached yet
     * (i.e. this is the first message for this target since the node last started).
     * Deliberately NOT computeIfAbsent(): hydration can block briefly on I/O, and
     * blocking inside a ConcurrentHashMap compute callback is unsafe/discouraged - so the
     * (rare, harmless-if-duplicated) hydrate call happens outside any map computation,
     * with putIfAbsent resolving the harmless race if two threads hydrate the same target
     * at once.
     */
    private AtomicInteger getOrHydrateCounter(TbContext ctx, TbMsg msg, String target) {
        AtomicInteger cached = consecutiveConnectFailures.get(target);
        if (cached != null) {
            return cached;
        }
        int hydrated = hydrateFailureCount(ctx, msg);
        AtomicInteger created = new AtomicInteger(hydrated);
        AtomicInteger existing = consecutiveConnectFailures.putIfAbsent(target, created);
        return existing != null ? existing : created;
    }

    /**
     * One-time (per target, per node lifetime) read of the durable failure count from the
     * device's SERVER_SCOPE attribute. Runs on the external-call executor, which already
     * blocks for TCP I/O, so a short bounded block here (ATTRIBUTE_HYDRATE_TIMEOUT_MS) to
     * read one attribute is consistent with what this thread already does - and it is only
     * ever paid once per target after a (re)start, never on the normal cached path.
     * Any failure here (service unavailable, timeout, no prior value) safely defaults to 0
     * rather than blocking indefinitely or failing the actual downlink command over it.
     */
    private int hydrateFailureCount(TbContext ctx, TbMsg msg) {
        try {
            ListenableFuture<Optional<AttributeKvEntry>> future = ctx.getAttributesService()
                    .find(ctx.getTenantId(), msg.getOriginator(), AttributeScope.SERVER_SCOPE, FAILURE_COUNT_ATTRIBUTE_KEY);
            Optional<AttributeKvEntry> entry = future.get(ATTRIBUTE_HYDRATE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            return entry.flatMap(AttributeKvEntry::getLongValue).map(Long::intValue).orElse(0);
        } catch (Exception e) {
            log.warn("Could not hydrate consecutive-connect-failure count for {} - assuming 0: {}",
                    msg.getOriginator(), e.getMessage());
            return 0;
        }
    }

    /**
     * Write-through: persists the current count to the device's SERVER_SCOPE attribute in
     * the background, never blocking the TCP command itself. If this fails or is never
     * reached (e.g. a crash right after the in-memory increment), the durable copy is left
     * one failure behind - a narrow, acceptable gap, and far better than losing the whole
     * count on every restart the way a plain in-memory-only counter would.
     */
    private void persistFailureCountAsync(TbContext ctx, TbMsg msg, int count) {
        try {
            AttributeKvEntry entry = new BaseAttributeKvEntry(
                    new LongDataEntry(FAILURE_COUNT_ATTRIBUTE_KEY, (long) count), System.currentTimeMillis());
            ListenableFuture<AttributesSaveResult> future = ctx.getAttributesService()
                    .save(ctx.getTenantId(), msg.getOriginator(), AttributeScope.SERVER_SCOPE, entry);
            Futures.addCallback(future, new FutureCallback<AttributesSaveResult>() {
                @Override
                public void onSuccess(AttributesSaveResult result) {
                    // Durable copy updated - nothing else to do.
                }

                @Override
                public void onFailure(Throwable t) {
                    log.warn("Failed to persist consecutive-connect-failure count ({}) for {}: {}",
                            count, msg.getOriginator(), t.getMessage());
                }
            }, ctx.getDbCallbackExecutor());
        } catch (Exception e) {
            log.warn("Could not schedule persistence of consecutive-connect-failure count ({}) for {}: {}",
                    count, msg.getOriginator(), e.getMessage());
        }
    }

    /**
     * Called on every CONNECT-phase failure only (a WRITE/READ-phase failure means the
     * connection itself succeeded, so it neither increments nor resets this). Increments
     * the per-target count, tags the message with the running count, and - the moment the
     * count exactly reaches alarmThreshold - flags alarm_action=RAISE exactly once (not on
     * every failure after that: incrementAndGet() hands each integer value to exactly one
     * caller, so "== alarmThreshold" can never fire twice for the same threshold crossing)
     * for a downstream rule chain's Create Alarm node to act on.
     *
     * @param metaData the metadata object that will actually flow downstream (the failure
     *                  message's own copy) - mutated directly, not {@code msg.getMetaData()}.
     */
    private void recordConnectFailure(TbContext ctx, TbMsg msg, String target, TbMsgMetaData metaData) {
        AtomicInteger counter = getOrHydrateCounter(ctx, msg, target);
        int count = counter.incrementAndGet();
        persistFailureCountAsync(ctx, msg, count);

        if (metaData != null) {
            metaData.putValue("consecutive_failures", String.valueOf(count));
            if (count == alarmThreshold) {
                metaData.putValue("alarm_action", "RAISE");
            }
        }
    }

    /**
     * Called on every fully successful round-trip (CONNECT and WRITE/READ both
     * succeeded). Resets the per-target count to 0. If the count had actually crossed
     * alarmThreshold before this success (i.e. an alarm was plausibly raised), flags
     * alarm_action=CLEAR for a downstream Clear Alarm node - a target that was already
     * healthy succeeding never gets a spurious CLEAR.
     *
     * @param metaData the metadata object that will actually flow downstream (the success
     *                  message's own copy) - mutated directly, not {@code msg.getMetaData()}.
     */
    private void recordConnectSuccess(TbContext ctx, TbMsg msg, String target, TbMsgMetaData metaData) {
        AtomicInteger counter = getOrHydrateCounter(ctx, msg, target);
        int previous = counter.getAndSet(0);
        if (previous > 0) {
            persistFailureCountAsync(ctx, msg, 0);
        }
        if (previous >= alarmThreshold && metaData != null) {
            metaData.putValue("alarm_action", "CLEAR");
        }
    }

    // Helper: create SSLSocketFactory from PEM strings (CA, client cert, private
    // key)
    private javax.net.ssl.SSLSocketFactory createSSLSocketFactoryFromPem(String caPem, String certPem, String keyPem,
            String keyPassword, boolean verifyServerCert) throws Exception {
        java.security.KeyStore trustStore = java.security.KeyStore.getInstance(java.security.KeyStore.getDefaultType());
        trustStore.load(null, null);
        if (caPem != null && !caPem.isEmpty()) {
            java.security.cert.CertificateFactory cf = java.security.cert.CertificateFactory.getInstance("X.509");
            java.io.ByteArrayInputStream bis = new java.io.ByteArrayInputStream(
                    caPem.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.security.cert.Certificate caCert = cf.generateCertificate(bis);
            trustStore.setCertificateEntry("ca-cert", caCert);
        }
        javax.net.ssl.TrustManagerFactory tmf = javax.net.ssl.TrustManagerFactory
                .getInstance(javax.net.ssl.TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        javax.net.ssl.TrustManager[] trustManagers = tmf.getTrustManagers();
        if (!verifyServerCert) {
            trustManagers = new javax.net.ssl.TrustManager[] { new javax.net.ssl.X509TrustManager() {
                public java.security.cert.X509Certificate[] getAcceptedIssuers() {
                    return new java.security.cert.X509Certificate[0];
                }

                public void checkClientTrusted(java.security.cert.X509Certificate[] certs, String authType) {
                }

                public void checkServerTrusted(java.security.cert.X509Certificate[] certs, String authType) {
                }
            } };
        }
        javax.net.ssl.KeyManager[] kms = null;
        if (certPem != null && !certPem.isEmpty() && keyPem != null && !keyPem.isEmpty()) {
            java.security.KeyStore keyStore = java.security.KeyStore
                    .getInstance(java.security.KeyStore.getDefaultType());
            keyStore.load(null, null);
            java.security.cert.CertificateFactory cf = java.security.cert.CertificateFactory.getInstance("X.509");
            java.io.ByteArrayInputStream certBis = new java.io.ByteArrayInputStream(
                    certPem.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            java.security.cert.Certificate clientCert = cf.generateCertificate(certBis);
            java.security.PrivateKey privateKey = loadPrivateKeyFromPem(keyPem, keyPassword);
            keyStore.setKeyEntry("client-key", privateKey,
                    keyPassword != null ? keyPassword.toCharArray() : new char[0],
                    new java.security.cert.Certificate[] { clientCert });
            javax.net.ssl.KeyManagerFactory kmf = javax.net.ssl.KeyManagerFactory
                    .getInstance(javax.net.ssl.KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(keyStore, keyPassword != null ? keyPassword.toCharArray() : new char[0]);
            kms = kmf.getKeyManagers();
        }
        javax.net.ssl.SSLContext ctx = javax.net.ssl.SSLContext.getInstance("TLS");
        ctx.init(kms, trustManagers, null);
        return ctx.getSocketFactory();
    }

    // Helper: parse PEM private key (PKCS#8, PKCS#1 RSA, or SEC1 EC)
    private java.security.PrivateKey loadPrivateKeyFromPem(String pem, String password) throws Exception {
        String trimmedPem = pem.trim();

        // Detect key format from PEM header
        boolean isPkcs1Rsa = trimmedPem.contains("-----BEGIN RSA PRIVATE KEY-----");
        boolean isSec1Ec = trimmedPem.contains("-----BEGIN EC PRIVATE KEY-----");
        boolean isPkcs8 = trimmedPem.contains("-----BEGIN PRIVATE KEY-----");

        // Strip PEM headers/footers and whitespace
        String privKeyPEM = pem.replaceAll("-----BEGIN (.*)-----", "")
                .replaceAll("-----END (.*)-----(\\r)?\\n?", "")
                .replaceAll("\\s", "");
        byte[] encoded = java.util.Base64.getDecoder().decode(privKeyPEM);

        if (isPkcs8) {
            // Standard PKCS#8 format - try RSA first, then EC
            java.security.spec.PKCS8EncodedKeySpec keySpec = new java.security.spec.PKCS8EncodedKeySpec(encoded);
            try {
                return java.security.KeyFactory.getInstance("RSA").generatePrivate(keySpec);
            } catch (Exception e) {
                return java.security.KeyFactory.getInstance("EC").generatePrivate(keySpec);
            }
        } else if (isPkcs1Rsa) {
            // PKCS#1 RSA format - need to wrap in PKCS#8 structure
            byte[] pkcs8Bytes = wrapRsaPkcs1InPkcs8(encoded);
            java.security.spec.PKCS8EncodedKeySpec keySpec = new java.security.spec.PKCS8EncodedKeySpec(pkcs8Bytes);
            return java.security.KeyFactory.getInstance("RSA").generatePrivate(keySpec);
        } else if (isSec1Ec) {
            // SEC1 EC format - parse the EC parameters and private key
            return parseEc1PrivateKey(encoded);
        } else {
            // Unknown format - try PKCS#8 as fallback
            java.security.spec.PKCS8EncodedKeySpec keySpec = new java.security.spec.PKCS8EncodedKeySpec(encoded);
            try {
                return java.security.KeyFactory.getInstance("RSA").generatePrivate(keySpec);
            } catch (Exception e) {
                return java.security.KeyFactory.getInstance("EC").generatePrivate(keySpec);
            }
        }
    }

    // Wrap PKCS#1 RSA private key in PKCS#8 structure
    private byte[] wrapRsaPkcs1InPkcs8(byte[] pkcs1Bytes) throws Exception {
        byte[] rsaOid = new byte[] { 0x06, 0x09, 0x2a, (byte) 0x86, 0x48, (byte) 0x86, (byte) 0xf7, 0x0d, 0x01, 0x01,
                0x01 };
        byte[] nullTag = new byte[] { 0x05, 0x00 };
        byte[] algIdSeq = buildAsn1Sequence(concatBytes(rsaOid, nullTag));
        byte[] octetString = buildAsn1OctetString(pkcs1Bytes);
        byte[] version = new byte[] { 0x02, 0x01, 0x00 };
        byte[] pkcs8Content = concatBytes(version, concatBytes(algIdSeq, octetString));
        return buildAsn1Sequence(pkcs8Content);
    }

    // Parse SEC1 EC private key format
    private java.security.PrivateKey parseEc1PrivateKey(byte[] sec1Bytes) throws Exception {
        byte[] curveOid = extractCurveOidFromSec1(sec1Bytes);
        if (curveOid == null) {
            curveOid = new byte[] { 0x06, 0x08, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x03, 0x01, 0x07 };
        }
        byte[] ecOid = new byte[] { 0x06, 0x07, 0x2a, (byte) 0x86, 0x48, (byte) 0xce, 0x3d, 0x02, 0x01 };
        byte[] algIdContent = concatBytes(ecOid, curveOid);
        byte[] algIdSeq = buildAsn1Sequence(algIdContent);
        byte[] octetString = buildAsn1OctetString(sec1Bytes);
        byte[] version = new byte[] { 0x02, 0x01, 0x00 };
        byte[] pkcs8Content = concatBytes(version, concatBytes(algIdSeq, octetString));
        byte[] pkcs8Bytes = buildAsn1Sequence(pkcs8Content);
        java.security.spec.PKCS8EncodedKeySpec keySpec = new java.security.spec.PKCS8EncodedKeySpec(pkcs8Bytes);
        return java.security.KeyFactory.getInstance("EC").generatePrivate(keySpec);
    }

    // Extract curve OID from SEC1 structure
    private byte[] extractCurveOidFromSec1(byte[] sec1Bytes) {
        int pos = 0;
        if (sec1Bytes[pos] != 0x30)
            return null;
        pos++;
        pos += lengthOfLength(sec1Bytes, pos);
        if (sec1Bytes[pos] != 0x02)
            return null;
        pos++;
        int verLen = sec1Bytes[pos] & 0xFF;
        pos += 1 + verLen;
        if (sec1Bytes[pos] != 0x04)
            return null;
        pos++;
        int keyLen = readAsn1Length(sec1Bytes, pos);
        pos += lengthOfLength(sec1Bytes, pos) + keyLen;
        if (pos < sec1Bytes.length && (sec1Bytes[pos] & 0xFF) == 0xA0) {
            pos++;
            int paramLen = readAsn1Length(sec1Bytes, pos);
            pos += lengthOfLength(sec1Bytes, pos);
            byte[] oid = new byte[paramLen];
            System.arraycopy(sec1Bytes, pos, oid, 0, paramLen);
            return oid;
        }
        return null;
    }

    private int readAsn1Length(byte[] data, int pos) {
        int len = data[pos] & 0xFF;
        if (len < 128)
            return len;
        int numBytes = len & 0x7F;
        len = 0;
        for (int i = 0; i < numBytes; i++) {
            len = (len << 8) | (data[pos + 1 + i] & 0xFF);
        }
        return len;
    }

    private int lengthOfLength(byte[] data, int pos) {
        int len = data[pos] & 0xFF;
        if (len < 128)
            return 1;
        return 1 + (len & 0x7F);
    }

    private byte[] buildAsn1Sequence(byte[] content) {
        return buildAsn1Tagged((byte) 0x30, content);
    }

    private byte[] buildAsn1OctetString(byte[] content) {
        return buildAsn1Tagged((byte) 0x04, content);
    }

    private byte[] buildAsn1Tagged(byte tag, byte[] content) {
        byte[] lenBytes = encodeAsn1Length(content.length);
        byte[] result = new byte[1 + lenBytes.length + content.length];
        result[0] = tag;
        System.arraycopy(lenBytes, 0, result, 1, lenBytes.length);
        System.arraycopy(content, 0, result, 1 + lenBytes.length, content.length);
        return result;
    }

    private byte[] encodeAsn1Length(int len) {
        if (len < 128) {
            return new byte[] { (byte) len };
        } else if (len < 256) {
            return new byte[] { (byte) 0x81, (byte) len };
        } else if (len < 65536) {
            return new byte[] { (byte) 0x82, (byte) (len >> 8), (byte) len };
        } else {
            return new byte[] { (byte) 0x83, (byte) (len >> 16), (byte) (len >> 8), (byte) len };
        }
    }

    private byte[] concatBytes(byte[] a, byte[] b) {
        byte[] result = new byte[a.length + b.length];
        System.arraycopy(a, 0, result, 0, a.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

}
