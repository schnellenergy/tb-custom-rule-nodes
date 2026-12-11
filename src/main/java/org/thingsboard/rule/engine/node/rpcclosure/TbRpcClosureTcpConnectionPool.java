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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLSocketFactory;

import lombok.extern.slf4j.Slf4j;

/**
 * Connection pool for {@link TbRpcClosureTcpClient} instances.
 *
 * <p>Changes for SmartLights_2.0 issues #4434 / #4435:
 * <ul>
 *   <li><strong>One-socket-per-target hard cap</strong> — the SEMC device accepts
 *       exactly one TCP connection at a time. When a second {@link #borrowClient}
 *       arrives for the same {@code host:port} while one is already in use, it waits
 *       its turn (first come, first served) for at most the supplied {@code maxWaitMs}
 *       instead of being rejected or dialling a second socket. Only if the wait runs out
 *       is a {@link TbRpcClosureTcpException} with phase {@code POOL} and error-class
 *       {@code WAIT_TIMEOUT} thrown. Back-to-back block requests for one meter therefore
 *       never fail with "concurrent access rejected".</li>
 *   <li><strong>Max-idle eviction</strong> — sockets returned to the idle queue are
 *       timestamped. On the next borrow, sockets older than {@code maxIdleMs} are
 *       closed and discarded; a fresh connection is made instead. Default
 *       {@code maxIdleMs = 120 000} (2 min, below the SEMC teardown window).</li>
 *   <li><strong>Per-call timeouts</strong> — {@code connectTimeoutMs} and
 *       {@code readTimeoutMs} are passed per-call (derived from RPC metadata by the
 *       node) rather than stored as pool-wide configuration.</li>
 *   <li><strong>Structured logging</strong> — key pool events are logged with a
 *       {@code pool.*} marker for future Micrometer integration.</li>
 * </ul>
 */
@Slf4j
public class TbRpcClosureTcpConnectionPool {

    private final int maxConnections;
    private final boolean keepAlive;
    private final int maxIdleMs;

    /** One gate per target: at most one client is checked out for a given key at a time. */
    private final ConcurrentMap<String, TargetGate> gates = new ConcurrentHashMap<>();

    /**
     * Fair single-permit gate. {@link #release()} is idempotent so a client that is
     * returned/discarded more than once can never inflate the permit count.
     */
    private static final class TargetGate {
        private final Semaphore permit = new Semaphore(1, true);
        private final AtomicBoolean held = new AtomicBoolean(false);

        boolean tryAcquire(long waitMs) throws InterruptedException {
            if (!permit.tryAcquire(Math.max(0L, waitMs), TimeUnit.MILLISECONDS)) {
                return false;
            }
            held.set(true);
            return true;
        }

        void release() {
            if (held.compareAndSet(true, false)) {
                permit.release();
            }
        }
    }

    /** Idle (returned) clients, at most one per key. */
    private final ConcurrentMap<String, IdleEntry> idleClients = new ConcurrentHashMap<>();

    /** Wraps a client with the timestamp at which it was returned to the pool. */
    private static class IdleEntry {
        final TbRpcClosureTcpClient client;
        final long returnedAt;

        IdleEntry(TbRpcClosureTcpClient client) {
            this.client = client;
            this.returnedAt = System.currentTimeMillis();
        }
    }

    /**
     * @param maxConnections maximum number of connections per target (currently
     *                       only the value {@code 1} is meaningful for SEMC devices)
     * @param keepAlive      whether sockets should use TCP keep-alive
     * @param maxIdleMs      maximum idle time in milliseconds before a socket is
     *                       evicted from the pool; {@code 0} disables idle eviction
     */
    public TbRpcClosureTcpConnectionPool(int maxConnections, boolean keepAlive, int maxIdleMs) {
        this.maxConnections = maxConnections;
        this.keepAlive = keepAlive;
        this.maxIdleMs = maxIdleMs;
    }

    private String getKey(String host, int port) {
        return host + ":" + port;
    }

    /**
     * Borrows without waiting: fails with {@code POOL/WAIT_TIMEOUT} if the target is in use.
     * Prefer the variant that takes {@code maxWaitMs}.
     */
    public TbRpcClosureTcpClient borrowClient(String host, int port, boolean tls, SSLSocketFactory sslFactory,
            int connectTimeoutMs, int readTimeoutMs, String cmdId) throws TbRpcClosureTcpException {
        return borrowClient(host, port, tls, sslFactory, connectTimeoutMs, readTimeoutMs, cmdId, 0L);
    }

    /**
     * Borrows a client for the given target, waiting up to {@code maxWaitMs} for any
     * command already running against the same meter to finish.
     *
     * <p>If the wait runs out, a {@link TbRpcClosureTcpException} with phase {@code POOL} /
     * errorClass {@code WAIT_TIMEOUT} is thrown — no dial is attempted.
     *
     * <p>If an idle client exists but has been idle longer than {@code maxIdleMs},
     * it is closed and evicted; a fresh connection is made in its place.
     *
     * @param connectTimeoutMs TCP handshake budget (derived from RPC metadata)
     * @param readTimeoutMs    read budget (derived from RPC metadata)
     * @param cmdId            correlation ID for error enrichment (may be null)
     * @param maxWaitMs        longest time to wait for the meter's turn
     */
    public TbRpcClosureTcpClient borrowClient(String host, int port, boolean tls, SSLSocketFactory sslFactory,
            int connectTimeoutMs, int readTimeoutMs, String cmdId, long maxWaitMs) throws TbRpcClosureTcpException {
        String key = getKey(host, port);

        // ── Wait for the meter's turn: one socket per target ────────────────
        TargetGate gate = gates.computeIfAbsent(key, k -> new TargetGate());
        long waitStartedAt = System.currentTimeMillis();
        boolean acquired;
        try {
            acquired = gate.tryAcquire(maxWaitMs);
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            throw new TbRpcClosureTcpException("POOL", "Interrupted",
                    "Interrupted while waiting for the downlink to " + key + " to become free.",
                    key, cmdId, ie);
        }
        long waitedMs = System.currentTimeMillis() - waitStartedAt;
        if (!acquired) {
            log.warn("[pool.wait_timeout] target={} cmdId={} waitedMs={}", key, cmdId, waitedMs);
            throw new TbRpcClosureTcpException("POOL", "WAIT_TIMEOUT",
                    "Waited " + waitedMs + " ms for the previous downlink to " + key + " to finish.",
                    key, cmdId);
        }
        if (waitedMs >= 50) {
            log.info("[pool.waited] target={} cmdId={} waitedMs={}", key, cmdId, waitedMs);
        }

        // ── Idle eviction ───────────────────────────────────────────────────
        IdleEntry entry = idleClients.remove(key);
        TbRpcClosureTcpClient client = null;

        if (entry != null) {
            long idleMs = System.currentTimeMillis() - entry.returnedAt;
            if (maxIdleMs > 0 && idleMs >= maxIdleMs) {
                log.info("[pool.evicted] target={} idleMs={}", key, idleMs);
                entry.client.close();
                entry = null;
            } else if (!entry.client.isValid()) {
                log.info("[pool.evicted] target={} reason=invalid", key);
                entry.client.close();
                entry = null;
            } else {
                client = entry.client;
                log.debug("[pool.reused] target={} idleMs={}", key, idleMs);
            }
        }

        // ── Connect if needed ───────────────────────────────────────────────
        if (client == null) {
            try {
                client = TbTcpRpcClosureNode.clientFactory.create(host, port, tls, sslFactory,
                        connectTimeoutMs, readTimeoutMs, keepAlive);
                client.connect(connectTimeoutMs, readTimeoutMs);
                log.info("[pool.open] target={}", key);
            } catch (TbRpcClosureTcpException te) {
                gate.release(); // free the meter's turn on connect failure
                throw te;
            } catch (Exception e) {
                gate.release();
                throw new TbRpcClosureTcpException("CONNECT", e.getClass().getSimpleName(),
                        "Failed to connect to " + key + ": " + e.getMessage(), key, cmdId, e);
            }
        }

        return client;
    }

    /**
     * Returns a healthy client to the idle pool so it can be reused.
     * Releases the in-use flag for the target.
     */
    public void returnClient(TbRpcClosureTcpClient client, String host, int port) {
        if (client == null) {
            return;
        }
        String key = getKey(host, port);

        if (client.isValid()) {
            idleClients.put(key, new IdleEntry(client));
            log.debug("[pool.idle] target={}", key);
        } else {
            client.close();
            log.info("[pool.closed] target={} reason=invalid_on_return", key);
        }

        TargetGate gate = gates.get(key);
        if (gate != null) {
            gate.release();
        }
    }

    /**
     * Closes a client that encountered an error and releases the in-use flag.
     */
    public void discardClient(TbRpcClosureTcpClient client, String host, int port) {
        if (client == null) {
            return;
        }
        String key = getKey(host, port);
        client.close();
        log.info("[pool.evicted] target={} reason=discard", key);

        TargetGate gate = gates.get(key);
        if (gate != null) {
            gate.release();
        }
    }

    /**
     * Closes all idle clients and resets pool state. Called during node destroy.
     */
    public void closeAll() {
        for (Map.Entry<String, IdleEntry> e : idleClients.entrySet()) {
            e.getValue().client.close();
        }
        idleClients.clear();
        gates.clear();
    }
}
