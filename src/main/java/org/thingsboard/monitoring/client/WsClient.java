/**
 * Copyright © 2016-2026 The Thingsboard Authors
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
package org.thingsboard.monitoring.client;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.RandomUtils;
import org.apache.commons.lang3.StringUtils;
import org.java_websocket.client.WebSocketClient;
import org.java_websocket.exceptions.WebsocketNotConnectedException;
import org.java_websocket.framing.CloseFrame;
import org.java_websocket.handshake.ServerHandshake;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.data.cmd.AuthCmd;
import org.thingsboard.monitoring.data.cmd.CmdsWrapper;
import org.thingsboard.monitoring.data.cmd.EntityDataCmd;
import org.thingsboard.monitoring.data.cmd.EntityDataUpdate;
import org.thingsboard.monitoring.data.cmd.LatestValueCmd;
import org.thingsboard.server.common.data.EntityType;
import org.thingsboard.server.common.data.query.EntityDataPageLink;
import org.thingsboard.server.common.data.query.EntityDataQuery;
import org.thingsboard.server.common.data.query.EntityKey;
import org.thingsboard.server.common.data.query.EntityKeyType;
import org.thingsboard.server.common.data.query.EntityListFilter;

import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.Socket;
import java.net.URI;
import java.nio.channels.NotYetConnectedException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Lock;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Collectors;

@Slf4j
public class WsClient extends WebSocketClient implements AutoCloseable {

    public final List<JsonNode> lastMsgs = new ArrayList<>();
    private CountDownLatch reply;
    private CountDownLatch update;

    private final Lock updateLock = new ReentrantLock();

    private final long requestTimeoutMs;

    // set once the socket closes, so a later failure can report why
    private volatile String closeInfo;
    private volatile int closeCode;

    // BaseMonitoringService falls back to a JWT only on this exception, and only if isInvalidPayload()
    public static class ClosedException extends IllegalStateException {
        private final int closeCode;

        public ClosedException(String message, int closeCode) {
            super(message);
            this.closeCode = closeCode;
        }

        public ClosedException(String message, Throwable cause, int closeCode) {
            super(message, cause);
            this.closeCode = closeCode;
        }

        // pre-4.4 servers close with this code on an AuthCmd carrying the unknown apiKey field
        public boolean isInvalidPayload() {
            return closeCode == CloseFrame.NO_UTF8;
        }
    }

    public WsClient(URI serverUri, long requestTimeoutMs) {
        super(serverUri);
        this.requestTimeoutMs = requestTimeoutMs;
    }

    @Override
    public void onOpen(ServerHandshake serverHandshake) {
    }

    @Override
    public void onMessage(String s) {
        if (s == null) {
            return;
        }
        updateLock.lock();
        try {
            JsonNode msg = JacksonUtil.toJsonNode(s);
            lastMsgs.add(msg);
            log.trace("Received new msg: {}", msg.toPrettyString());
            if (update != null) {
                update.countDown();
            }
            if (reply != null) {
                reply.countDown();
            }
        } finally {
            updateLock.unlock();
        }
    }

    @Override
    public void onClose(int code, String reason, boolean remote) {
        this.closeCode = code;
        this.closeInfo = "WebSocket closed (code=" + code + ", reason=" + reason + ")";
        updateLock.lock();
        try {
            if (reply != null) {
                reply.countDown();
            }
        } finally {
            updateLock.unlock();
        }
        log.debug("WebSocket client is closed (code={}, reason={}, remote={})", code, reason, remote);
    }

    @Override
    public void onError(Exception e) {
        // after abort(), the background connect attempt failing on its closed socket isn't a new error
        if (isClosed()) {
            log.debug("WebSocket client error after close:", e);
            return;
        }
        log.error("WebSocket client error:", e);
    }

    // connectBlocking() leaves a timed-out attempt running in the background, and it can still open a
    // session later that nothing ever closes - closing the socket stops both connect and handshake
    public void abort() throws IOException {
        closeConnection(CloseFrame.NEVER_CONNECTED, "aborted");
        Socket socket = getSocket();
        if (socket != null) {
            socket.close();
        }
    }

    public void registerWaitForUpdates(int count) {
        updateLock.lock();
        try {
            lastMsgs.clear();
            update = new CountDownLatch(count);
        } finally {
            updateLock.unlock();
        }
        log.trace("Registered wait for update");
    }

    @Override
    public void send(String text) throws NotYetConnectedException {
        updateLock.lock();
        try {
            lastMsgs.clear();
            reply = new CountDownLatch(1);
        } finally {
            updateLock.unlock();
        }
        try {
            super.send(text);
        } catch (WebsocketNotConnectedException e) {
            throw new ClosedException("Failed to send WS message" + closeInfo(), e, closeCode);
        } catch (RuntimeException e) {
            throw new IllegalStateException("Failed to send WS message" + closeInfo(), e);
        }
    }

    public WsClient subscribeForTelemetry(List<UUID> devices, List<String> keys) {
        EntityDataCmd cmd = new EntityDataCmd();
        cmd.setCmdId(RandomUtils.secure().randomInt(0, 1000));

        EntityListFilter devicesFilter = new EntityListFilter();
        devicesFilter.setEntityType(EntityType.DEVICE);
        devicesFilter.setEntityList(devices.stream().map(UUID::toString).collect(Collectors.toList()));
        EntityDataPageLink pageLink = new EntityDataPageLink(100, 0, null, null);
        EntityDataQuery devicesQuery = new EntityDataQuery(devicesFilter, pageLink, Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        cmd.setQuery(devicesQuery);

        LatestValueCmd latestCmd = new LatestValueCmd();
        latestCmd.setKeys(keys.stream().map(key -> new EntityKey(EntityKeyType.TIME_SERIES, key)).toList());
        cmd.setLatestCmd(latestCmd);

        CmdsWrapper wrapper = new CmdsWrapper();
        wrapper.setCmds(List.of(cmd));

        send(JacksonUtil.toString(wrapper));
        return this;
    }

    // must be the connection's first message - /api/ws has no ?token= query param
    public WsClient authenticate(AuthCmd authCmd) {
        CmdsWrapper wrapper = new CmdsWrapper();
        wrapper.setAuthCmd(authCmd);
        send(JacksonUtil.toString(wrapper));
        return this;
    }

    public List<JsonNode> waitForUpdates(long ms) {
        log.trace("update latch count: {}", update.getCount());
        try {
            if (update.await(ms, TimeUnit.MILLISECONDS)) {
                log.trace("Waited for update");
                return getLastMsgs();
            }
        } catch (InterruptedException e) {
            log.debug("Failed to await reply", e);
        }
        log.trace("No update arrived within {} ms", ms);
        return null;
    }

    public JsonNode waitForReply() {
        try {
            if (reply.await(requestTimeoutMs, TimeUnit.MILLISECONDS)) {
                log.trace("Waited for reply");
                List<JsonNode> lastMsgs = getLastMsgs();
                if (lastMsgs.isEmpty() && closeInfo != null) {
                    throw new ClosedException("WS closed before a reply arrived" + closeInfo(), closeCode);
                }
                return lastMsgs.isEmpty() ? null : lastMsgs.get(0);
            }
        } catch (InterruptedException e) {
            log.debug("Failed to await reply", e);
        }
        log.trace("No reply arrived within {} ms", requestTimeoutMs);
        throw new IllegalStateException("No WS reply arrived within " + requestTimeoutMs + " ms");
    }

    String closeInfo() {
        return closeInfo == null ? "" : " - " + closeInfo;
    }

    private List<JsonNode> getLastMsgs() {
        if (lastMsgs.isEmpty()) {
            return lastMsgs;
        }
        List<JsonNode> errors = lastMsgs.stream()
                .map(msg -> msg.get("errorMsg"))
                .filter(errorMsg -> errorMsg != null && !errorMsg.isNull() && StringUtils.isNotEmpty(errorMsg.asText()))
                .toList();
        if (!errors.isEmpty()) {
            throw new RuntimeException("WS error from server: " + errors.stream()
                    .map(JsonNode::asText)
                    .collect(Collectors.joining(", ")));
        }
        return lastMsgs;
    }

    public Map<String, String> getLatest(UUID deviceId) {
        Map<String, String> updates = new HashMap<>();
        getLastMsgs().forEach(msg -> {
            EntityDataUpdate update = JacksonUtil.treeToValue(msg, EntityDataUpdate.class);
            Map<String, String> latest = update.getLatest(deviceId);
            updates.putAll(latest);
        });
        return updates;
    }

    @Override
    protected void onSetSSLParameters(SSLParameters sslParameters) {
        sslParameters.setEndpointIdentificationAlgorithm(null);
    }

}