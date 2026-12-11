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

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.thingsboard.common.util.ListeningExecutor;
import org.thingsboard.rule.engine.api.TbContext;
import org.thingsboard.rule.engine.api.TbNodeConfiguration;
import org.thingsboard.server.cluster.TbClusterService;
import org.thingsboard.server.common.data.id.DeviceId;
import org.thingsboard.server.common.msg.TbMsg;
import org.thingsboard.server.common.msg.TbMsgMetaData;
import org.thingsboard.server.common.data.rpc.RpcError;
import org.thingsboard.server.common.msg.rpc.FromDeviceRpcResponse;
import org.thingsboard.server.queue.TbQueueCallback;

import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

public class TbTcpRpcClosureNodeRpcTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private TbTcpRpcClosureNode node;
    private TbContext ctx;
    private TbClusterService clusterService;
    private TbRpcClosureTcpClient client;
    private TbTcpRpcClosureNode.ClientFactory originalFactory;

    @BeforeEach
    public void setup() throws Exception {
        originalFactory = TbTcpRpcClosureNode.clientFactory;
        client = mock(TbRpcClosureTcpClient.class);
        TbTcpRpcClosureNode.clientFactory = (h, p, t, ssl, ct, rt, ka) -> client;

        ctx = mock(TbContext.class);
        clusterService = mock(TbClusterService.class);
        when(ctx.getClusterService()).thenReturn(clusterService);
        ListeningExecutor executor = mock(ListeningExecutor.class);
        doAnswer(inv -> {
            ((Runnable) inv.getArgument(0)).run();
            return null;
        }).when(executor).execute(any(Runnable.class));
        when(ctx.getExternalCallExecutor()).thenReturn(executor);

        TbTcpRpcClosureNodeConfiguration config = new TbTcpRpcClosureNodeConfiguration();
        config.setHostKey("${tcpHost}");
        config.setPortKey("${tcpPort}");
        config.setTls(false);
        config.setPayloadType("TEXT");
        config.setResponseType("TEXT");
        node = new TbTcpRpcClosureNode();
        node.init(ctx, new TbNodeConfiguration(MAPPER.valueToTree(config)));
    }

    @AfterEach
    public void tearDown() {
        TbTcpRpcClosureNode.clientFactory = originalFactory;
    }

    private TbMsg msg(UUID requestUUID, String originServiceId, String oneway, String persistent) {
        return msg(requestUUID, originServiceId, oneway, persistent, "abc");
    }

    private TbMsg msg(UUID requestUUID, String originServiceId, String oneway, String persistent, String payload) {
        TbMsgMetaData md = new TbMsgMetaData();
        md.putValue("tcpHost", "127.0.0.1");
        md.putValue("tcpPort", "10550");
        if (requestUUID != null) {
            md.putValue("requestUUID", requestUUID.toString());
        }
        if (originServiceId != null) {
            md.putValue("originServiceId", originServiceId);
        }
        if (oneway != null) {
            md.putValue("oneway", oneway);
        }
        if (persistent != null) {
            md.putValue("persistent", persistent);
        }
        return TbMsg.newMsg().data("{\"payload\":\"" + payload + "\"}").metaData(md)
                .originator(new DeviceId(UUID.randomUUID())).build();
    }

    private FromDeviceRpcResponse capturePushedResponse(String expectedServiceId) {
        ArgumentCaptor<FromDeviceRpcResponse> captor = ArgumentCaptor.forClass(FromDeviceRpcResponse.class);
        verify(clusterService, times(1)).pushNotificationToCore(eq(expectedServiceId), captor.capture(), any(TbQueueCallback.class));
        return captor.getValue();
    }

    @Test
    public void closesOneWayRpcOnTcpSuccessWithReply() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null));

        FromDeviceRpcResponse pushed = capturePushedResponse("tb-core-1");
        assertEquals(id, pushed.getId());
        assertTrue(pushed.getError().isEmpty());
        JsonNode body = MAPPER.readTree(pushed.getResponse().orElseThrow());
        assertTrue(body.get("success").asBoolean());
        assertEquals(id.toString(), body.get("rpcId").asText());
        assertEquals("AQID", body.get("response").asText());
        verify(ctx).tellSuccess(any());
    }

    @Test
    public void doesNotCloseTwoWayRpcForNow() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-2", "false", null));

        verify(clusterService, never()).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));
        verify(ctx).tellSuccess(any());
    }

    @Test
    public void closesPersistentOneWayRpc() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", "true"));

        FromDeviceRpcResponse pushed = capturePushedResponse("tb-core-1");
        assertEquals(id, pushed.getId());
        assertTrue(MAPPER.readTree(pushed.getResponse().orElseThrow()).get("success").asBoolean());
    }

    @Test
    public void closesNonPersistentOneWayRpcExplicitly() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", "false"));

        assertEquals(id, capturePushedResponse("tb-core-1").getId());
    }

    @Test
    public void closesRpcOnTcpFailureWithRealError() throws Exception {
        when(client.sendRequest(anyString(), any(), any()))
                .thenThrow(new TbRpcClosureTcpException("READ", "SocketTimeoutException",
                        "Read timed out from 127.0.0.1:10550 after 5000 ms", "127.0.0.1:10550", "cmd1"));
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null));

        FromDeviceRpcResponse pushed = capturePushedResponse("tb-core-1");
        assertEquals(id, pushed.getId());
        JsonNode body = MAPPER.readTree(pushed.getResponse().orElseThrow());
        assertEquals(RpcError.TIMEOUT, pushed.getError().orElseThrow());
        assertEquals(false, body.get("success").asBoolean());
        assertEquals("SocketTimeoutException", body.get("error").get("class").asText());
        assertEquals("READ", body.get("error").get("phase").asText());
        assertTrue(body.get("error").get("detail").asText().contains("Read timed out"));
        verify(ctx).tellFailure(any(), any());
    }

    @Test
    public void mapsTcpFailuresToRpcErrors() {
        assertEquals(RpcError.FORBIDDEN, TbTcpRpcClosureNode.mapTcpError("CONNECT", "ConnectException"));
        assertEquals(RpcError.NO_ACTIVE_CONNECTION, TbTcpRpcClosureNode.mapTcpError("CONNECT", "SocketTimeoutException"));
        assertEquals(RpcError.TIMEOUT, TbTcpRpcClosureNode.mapTcpError("READ", "SocketTimeoutException"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError("READ", "SocketException"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError("READ", "EOFException"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError("WRITE", "SocketException"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError("POOL", "WAIT_TIMEOUT"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError("REQUEST", "InvalidPort"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError("UNKNOWN", "IOException"));
        assertEquals(RpcError.INTERNAL, TbTcpRpcClosureNode.mapTcpError(null, null));
    }

    @Test
    public void closesRpcOnConnectionRefusedAsForbidden() throws Exception {
        when(client.sendRequest(anyString(), any(), any()))
                .thenThrow(new TbRpcClosureTcpException("CONNECT", "ConnectException",
                        "Connection refused to 127.0.0.1:10550", "127.0.0.1:10550", "cmd1"));
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));
        assertEquals(RpcError.FORBIDDEN, capturePushedResponse("tb-core-1").getError().orElseThrow());
    }

    @Test
    public void closesRpcOnInvalidPort() {
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        m.getMetaData().putValue("tcpPort", "notaport");
        node.onMsg(ctx, m);

        FromDeviceRpcResponse pushed = capturePushedResponse("tb-core-1");
        assertEquals(RpcError.INTERNAL, pushed.getError().orElseThrow());
        assertTrue(pushed.getResponse().orElseThrow().contains("InvalidPort"));
    }

    @Test
    public void closesRpcOnlyOncePerRequestUuid() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "block1"));
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "block2"));
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "block3"));

        verify(clusterService, times(1)).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));
    }

    @Test
    public void doesNotCloseWhenNotAnRpcOrNoOriginService() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(null, "tb-core-1", "true", null));                  // no requestUUID: plain TCP request
        node.onMsg(ctx, msg(UUID.randomUUID(), null, "true", null));            // no originServiceId

        verify(clusterService, never()).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));
    }

    @Test
    public void tcpResultUnchangedWhenCloseThrows() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        doThrow(new IllegalStateException("boom")).when(clusterService)
                .pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        verify(ctx).tellSuccess(any());
    }

    @Test
    public void queueCallbackOutcomeNeverAffectsTcpResult() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        ArgumentCaptor<TbQueueCallback> captor = ArgumentCaptor.forClass(TbQueueCallback.class);
        verify(clusterService).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), captor.capture());
        captor.getValue().onSuccess(null);
        captor.getValue().onFailure(new RuntimeException("queue down"));

        verify(ctx).tellSuccess(any());
    }

    @Test
    public void deadlinePassedSkipsMeterAndClosesWithExpired() throws Exception {
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        m.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 1_000));
        node.onMsg(ctx, m);

        verify(client, never()).sendRequest(anyString(), any(), any());
        FromDeviceRpcResponse pushed = capturePushedResponse("tb-core-1");
        assertTrue(pushed.getResponse().orElseThrow().contains("Expired"));
        verify(ctx).tellFailure(any(), any());
    }

    @Test
    public void errorBodyDoesNotExposeMeterAddress() throws Exception {
        when(client.sendRequest(anyString(), any(), any()))
                .thenThrow(new TbRpcClosureTcpException("CONNECT", "ConnectException",
                        "Connection refused to 10.0.0.5:10550", "10.0.0.5:10550", "cmd1"));
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        String body = capturePushedResponse("tb-core-1").getResponse().orElseThrow();
        assertTrue(body.contains("<meter>"));
        assertTrue(!body.contains("10.0.0.5"));
    }

    @Test
    public void failedPushIsRetriedOnce() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        ArgumentCaptor<TbQueueCallback> captor = ArgumentCaptor.forClass(TbQueueCallback.class);
        verify(clusterService).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), captor.capture());
        captor.getValue().onFailure(new RuntimeException("queue blip"));

        verify(clusterService, times(2)).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));
    }

    @Test
    public void secondPushFailureIsNotRetriedAgain() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        ArgumentCaptor<TbQueueCallback> captor = ArgumentCaptor.forClass(TbQueueCallback.class);
        verify(clusterService).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), captor.capture());
        captor.getValue().onFailure(new RuntimeException("first"));
        ArgumentCaptor<TbQueueCallback> captor2 = ArgumentCaptor.forClass(TbQueueCallback.class);
        verify(clusterService, times(2)).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), captor2.capture());
        captor2.getValue().onFailure(new RuntimeException("second"));

        verify(clusterService, times(2)).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));
    }

    @Test
    public void chainGetsOnlyOneResultWhenSuccessHandOffFails() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        doThrow(new RuntimeException("chain rejected")).when(ctx).tellSuccess(any());
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        verify(ctx, times(1)).tellSuccess(any());
        verify(ctx, never()).tellFailure(any(), any());
    }

    @Test
    public void followUpBlockAfterDeadlineIsStillSentToMeter() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        m.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 1_000));
        m.getMetaData().putValue("rpcClosed", "true");
        node.onMsg(ctx, m);

        verify(client, times(1)).sendRequest(anyString(), any(), any());
        verify(ctx).tellSuccess(any());
    }

    @Test
    public void closedFlagIsSetOnSuccessOutput() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));

        ArgumentCaptor<TbMsg> out = ArgumentCaptor.forClass(TbMsg.class);
        verify(ctx).tellSuccess(out.capture());
        assertEquals("true", out.getValue().getMetaData().getValue("rpcClosed"));
    }

    // ── Duplicate guard ─────────────────────────────────────────────────────

    @Test
    public void redeliveredMessageIsDroppedWithoutSecondWrite() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        node.onMsg(ctx, m);
        node.onMsg(ctx, m); // the queue delivers the very same message again

        verify(client, times(1)).sendRequest(anyString(), any(), any());
        verify(ctx, times(1)).tellSuccess(any());
        verify(ctx, never()).tellFailure(any(), any());
        verify(ctx, times(1)).ack(m);
    }

    @Test
    public void sameCommandWithDifferentMessageIdIsDropped() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1"));
        TbMsg copy = msg(id, "tb-core-1", "true", null, "getBlock1"); // new message id, same request and payload
        node.onMsg(ctx, copy);

        verify(client, times(1)).sendRequest(anyString(), any(), any());
        verify(ctx, times(1)).tellSuccess(any());
        verify(ctx, never()).tellFailure(any(), any());
        verify(ctx, times(1)).ack(copy);
    }

    @Test
    public void duplicateArrivingWhileFirstIsStillRunningIsDropped() throws Exception {
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(client.sendRequest(anyString(), any(), any())).thenAnswer(inv -> {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
            return "{\"response\":\"AQID\"}";
        });
        UUID id = UUID.randomUUID();
        Thread first = new Thread(() -> node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1")));
        first.start();
        org.junit.jupiter.api.Assertions.assertTrue(started.await(5, TimeUnit.SECONDS));

        TbMsg copy = msg(id, "tb-core-1", "true", null, "getBlock1");
        node.onMsg(ctx, copy); // arrives while the first exchange is still waiting for the meter

        verify(ctx, never()).tellFailure(any(), any());
        verify(ctx, times(1)).ack(copy);
        verify(clusterService, never()).pushNotificationToCore(anyString(), any(FromDeviceRpcResponse.class), any(TbQueueCallback.class));

        release.countDown();
        first.join(5_000);
        verify(client, times(1)).sendRequest(anyString(), any(), any());
        verify(ctx, times(1)).tellSuccess(any());
        capturePushedResponse("tb-core-1"); // closed exactly once, by the first delivery
    }

    @Test
    public void failedCommandIsForgottenSoRetryIsSent() throws Exception {
        when(client.sendRequest(anyString(), any(), any()))
                .thenThrow(new TbRpcClosureTcpException("READ", "SocketTimeoutException",
                        "Read timed out", "127.0.0.1:10550", "cmd1"))
                .thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1"));
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1"));

        verify(client, times(2)).sendRequest(anyString(), any(), any());
        verify(ctx, times(1)).tellFailure(any(), any());
        verify(ctx, times(1)).tellSuccess(any());
    }

    @Test
    public void chainRetryWithBumpedRetryCountIsSent() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1"));
        TbMsg retry = msg(id, "tb-core-1", "true", null, "getBlock1");
        retry.getMetaData().putValue("tcpRetryCount", "1"); // Multi-Block Retry Handler re-sends the block
        node.onMsg(ctx, retry);

        verify(client, times(2)).sendRequest(anyString(), any(), any());
        verify(ctx, never()).ack(any());
    }

    @Test
    public void differentBlocksOfOneRequestAreAllSent() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1"));
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock2"));
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock3"));

        verify(client, times(3)).sendRequest(anyString(), any(), any());
        verify(ctx, times(3)).tellSuccess(any());
    }

    // ── Deadline ────────────────────────────────────────────────────────────

    @Test
    public void redeliveredCopyOfClosedRequestIsNotFailedByTheDeadline() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1")); // opens and closes the RPC

        TbMsg lateCopy = msg(id, "tb-core-1", "true", null, "getBlock1");
        lateCopy.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 16_000));
        node.onMsg(ctx, lateCopy); // queue redelivery after the deadline; no rpcClosed flag on it

        verify(ctx, never()).tellFailure(any(), any());
        verify(ctx, times(1)).ack(lateCopy);
        verify(client, times(1)).sendRequest(anyString(), any(), any());
    }

    @Test
    public void followUpBlockOfClosedRequestIsNotFailedByTheDeadlineEvenWithoutFlag() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        UUID id = UUID.randomUUID();
        node.onMsg(ctx, msg(id, "tb-core-1", "true", null, "getBlock1"));

        TbMsg block2 = msg(id, "tb-core-1", "true", null, "getBlock2");
        block2.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 5_000));
        node.onMsg(ctx, block2); // the chain dropped rpcClosed, the node still knows it closed this request

        verify(client, times(2)).sendRequest(anyString(), any(), any());
        verify(ctx, times(2)).tellSuccess(any());
        verify(ctx, never()).tellFailure(any(), any());
    }

    @Test
    public void expiredNewRequestStillFails() throws Exception {
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null, "getBlock1");
        m.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 1_000));
        node.onMsg(ctx, m);

        verify(client, never()).sendRequest(anyString(), any(), any());
        verify(ctx, times(1)).tellFailure(any(), any());
    }

    // ── Waiting for the meter's turn ────────────────────────────────────────

    @Test
    public void secondCommandToSameMeterWaitsInsteadOfBeingRejectedAsBusy() throws Exception {
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(client.sendRequest(anyString(), any(), any())).thenAnswer(inv -> {
            if ("slow".equals(inv.getArgument(0))) {
                firstStarted.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
            return "{\"response\":\"AQID\"}";
        });
        Thread first = new Thread(() -> node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null, "slow")));
        first.start();
        org.junit.jupiter.api.Assertions.assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

        Thread second = new Thread(() -> node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null, "next")));
        second.start();
        Thread.sleep(300);
        verify(ctx, never()).tellFailure(any(), any()); // waiting, not rejected
        verify(client, times(1)).sendRequest(anyString(), any(), any());

        release.countDown();
        first.join(5_000);
        second.join(5_000);
        verify(client, times(2)).sendRequest(anyString(), any(), any());
        verify(ctx, times(2)).tellSuccess(any());
        verify(ctx, never()).tellFailure(any(), any());
    }

    @Test
    public void waitingCommandFailsWithWaitTimeoutWhenMeterStaysBusy() throws Exception {
        TbTcpRpcClosureNodeConfiguration shortWait = new TbTcpRpcClosureNodeConfiguration();
        shortWait.setHostKey("${tcpHost}");
        shortWait.setPortKey("${tcpPort}");
        shortWait.setMaxWaitMs(200);
        TbTcpRpcClosureNode impatient = new TbTcpRpcClosureNode();
        impatient.init(ctx, new TbNodeConfiguration(MAPPER.valueToTree(shortWait)));

        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(client.sendRequest(anyString(), any(), any())).thenAnswer(inv -> {
            if ("slow".equals(inv.getArgument(0))) {
                firstStarted.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
            return "{\"response\":\"AQID\"}";
        });
        Thread first = new Thread(() -> impatient.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null, "slow")));
        first.start();
        org.junit.jupiter.api.Assertions.assertTrue(firstStarted.await(5, TimeUnit.SECONDS));

        impatient.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null, "next")); // waits 200 ms, then fails

        ArgumentCaptor<TbMsg> failed = ArgumentCaptor.forClass(TbMsg.class);
        verify(ctx, times(1)).tellFailure(failed.capture(), any());
        assertEquals("POOL", failed.getValue().getMetaData().getValue("tcpErrorPhase"));
        assertEquals("WAIT_TIMEOUT", failed.getValue().getMetaData().getValue("tcpErrorClass"));

        release.countDown();
        first.join(5_000);
        impatient.destroy();
    }

    // ── Read timeout taken from each command's own RPC timeout ─────────────────

    /** Read timeout (ms) the node handed to the client for the one command sent. */
    private int readTimeoutUsed() {
        ArgumentCaptor<Integer> read = ArgumentCaptor.forClass(Integer.class);
        verify(client, times(1)).setInvocationContext(anyInt(), read.capture(), anyString());
        return read.getValue();
    }

    private TbMsg msgWithExpiry(long expiresInMs) {
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        m.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() + expiresInMs));
        return m;
    }

    @Test
    public void readTimeoutFollowsTheRequestTimeoutOfAShortCommand() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msgWithExpiry(5_000));
        int read = readTimeoutUsed();
        assertTrue(read >= 1_000 && read <= 4_500, "read=" + read);
    }

    @Test
    public void readTimeoutFollowsTheRequestTimeoutOfALongCommand() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msgWithExpiry(20_000));
        int read = readTimeoutUsed();
        // far above the 5 000 ms fallback of the test node, and below the deadline
        assertTrue(read > 15_000 && read <= 19_500, "read=" + read);
    }

    @Test
    public void readTimeoutFallsBackToConfigWhenThereIsNoRequestTimeout() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msg(UUID.randomUUID(), "tb-core-1", "true", null));
        assertEquals(5_000, readTimeoutUsed());
    }

    @Test
    public void followUpBlockGetsTheCarriedRequestTimeoutAgain() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        m.getMetaData().putValue("rpcClosed", "true");
        m.getMetaData().putValue("rpcBudgetMs", "15000");
        m.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 60_000)); // long spent
        node.onMsg(ctx, m);
        int read = readTimeoutUsed();
        assertTrue(read > 14_000 && read <= 14_500, "read=" + read);
    }

    @Test
    public void followUpBlockWithoutCarriedTimeoutUsesTheConfiguredValue() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        TbMsg m = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        m.getMetaData().putValue("rpcClosed", "true");
        m.getMetaData().putValue("expirationTime", String.valueOf(System.currentTimeMillis() - 60_000));
        node.onMsg(ctx, m);
        assertEquals(5_000, readTimeoutUsed());
    }

    @Test
    public void closingMessageCarriesTheRequestTimeoutOnToFollowUpBlocks() throws Exception {
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        node.onMsg(ctx, msgWithExpiry(20_000));
        ArgumentCaptor<TbMsg> ok = ArgumentCaptor.forClass(TbMsg.class);
        verify(ctx).tellSuccess(ok.capture());
        long carried = Long.parseLong(ok.getValue().getMetaData().getValue("rpcBudgetMs"));
        assertTrue(carried > 19_000 && carried <= 20_000, "carried=" + carried);
    }

    @Test
    public void configuredReadTimeoutIsUsedWhenRequestTimeoutIsSwitchedOff() throws Exception {
        TbTcpRpcClosureNodeConfiguration config = new TbTcpRpcClosureNodeConfiguration();
        config.setHostKey("${tcpHost}");
        config.setPortKey("${tcpPort}");
        config.setPayloadType("TEXT");
        config.setResponseType("TEXT");
        config.setUseRequestTimeout(false);
        TbTcpRpcClosureNode off = new TbTcpRpcClosureNode();
        off.init(ctx, new TbNodeConfiguration(MAPPER.valueToTree(config)));
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        off.onMsg(ctx, msgWithExpiry(20_000));
        assertEquals(5_000, readTimeoutUsed());
        off.destroy();
    }

    @Test
    public void requestTimeoutIsOnWhenTheSavedConfigHasNoNewFields() throws Exception {
        // A node saved before the per-request timeout existed has none of the new settings in its JSON.
        String savedJson = "{\"hostKey\":\"${tcpHost}\",\"portKey\":\"${tcpPort}\",\"connectTimeout\":20000,"
                + "\"readTimeout\":15000,\"tls\":false,\"payloadType\":\"TEXT\",\"responseType\":\"TEXT\"}";
        TbTcpRpcClosureNode old = new TbTcpRpcClosureNode();
        old.init(ctx, new TbNodeConfiguration(MAPPER.readTree(savedJson)));
        when(client.sendRequest(anyString(), any(), any())).thenReturn("{\"response\":\"AQID\"}");
        old.onMsg(ctx, msgWithExpiry(5_000));
        int read = readTimeoutUsed();
        assertTrue(read >= 1_000 && read <= 4_500, "read=" + read + " (configured fallback is 15000)");
        old.destroy();
    }

    @Test
    public void resolvesRequestBudgetAndReadTimeout() {
        long now = 1_000_000L;
        TbMsg first = msg(UUID.randomUUID(), "tb-core-1", "true", null);
        assertEquals(5_000, TbTcpRpcClosureNode.resolveRequestBudgetMs(first, now + 5_000, false, now));
        assertEquals(0, TbTcpRpcClosureNode.resolveRequestBudgetMs(first, 0, false, now));
        assertEquals(0, TbTcpRpcClosureNode.resolveRequestBudgetMs(first, now - 1, false, now));
        assertEquals(0, TbTcpRpcClosureNode.resolveRequestBudgetMs(first, now + 5_000, true, now)); // closed, nothing carried

        assertEquals(4_500, TbTcpRpcClosureNode.resolveReadTimeoutMs(now + 5_000, now, 500, 1_000));
        assertEquals(1_000, TbTcpRpcClosureNode.resolveReadTimeoutMs(now + 800, now, 500, 1_000)); // floor
        assertEquals(1_000, TbTcpRpcClosureNode.resolveReadTimeoutMs(now - 5_000, now, 500, 1_000)); // already late
    }
}
