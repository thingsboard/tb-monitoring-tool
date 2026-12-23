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

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;

class RecordingWsServer extends WebSocketServer {

    private final BlockingQueue<String> received = new LinkedBlockingQueue<>();
    private final BlockingQueue<Boolean> started = new LinkedBlockingQueue<>();
    private volatile BiConsumer<WebSocket, String> onMessageHandler = (conn, message) -> {
    };

    RecordingWsServer() {
        super(new InetSocketAddress("localhost", 0));
    }

    void onMessage(BiConsumer<WebSocket, String> handler) {
        this.onMessageHandler = handler;
    }

    void awaitStart() throws InterruptedException {
        if (started.poll(5, TimeUnit.SECONDS) == null) {
            throw new IllegalStateException("Embedded WS server did not start in time");
        }
    }

    String awaitMessage() throws InterruptedException {
        String message = received.poll(5, TimeUnit.SECONDS);
        if (message == null) {
            throw new IllegalStateException("No message received by the embedded WS server in time");
        }
        return message;
    }

    boolean hasReceivedMessages() {
        return !received.isEmpty();
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        received.add(message);
        onMessageHandler.accept(conn, message);
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
    }

    @Override
    public void onStart() {
        started.add(true);
    }

}
