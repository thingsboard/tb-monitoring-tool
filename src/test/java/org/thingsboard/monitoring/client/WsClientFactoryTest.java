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

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.data.MonitoredServiceKey;
import org.thingsboard.monitoring.data.cmd.AuthCmd;
import org.thingsboard.monitoring.data.cmd.CmdsWrapper;
import org.thingsboard.monitoring.metrics.ProbeMetricsRecorder;
import org.thingsboard.monitoring.service.MonitoringReporter;
import org.thingsboard.monitoring.util.TbStopWatch;

import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

// The only place WS "connect" duration is recorded - exercised against a real embedded WS server
// rather than mocked, since WsClient.connectBlocking() is a real network call this factory owns.
class WsClientFactoryTest {

    private RecordingWsServer server;
    private WsClientFactory factory;
    private MonitoringReporter reporter;
    private ProbeMetricsRecorder probeMetricsRecorder;

    @BeforeEach
    void setUp() throws Exception {
        server = new RecordingWsServer();
        server.start();
        server.awaitStart();

        reporter = mock(MonitoringReporter.class);
        probeMetricsRecorder = mock(ProbeMetricsRecorder.class);
        factory = new WsClientFactory(reporter, probeMetricsRecorder, new TbStopWatch());
        ReflectionTestUtils.setField(factory, "baseUrl", "ws://localhost:" + server.getPort());
        ReflectionTestUtils.setField(factory, "requestTimeoutMs", 3000);
    }

    @AfterEach
    void tearDown() throws Exception {
        server.stop();
    }

    @Test
    void createClient_recordsConnectStageDuration() throws Exception {
        try (WsClient client = factory.createClient(AuthCmd.token("test-token"))) {
            assertClientConnected(client);
        }

        verify(probeMetricsRecorder).recordActionDuration(eq(MonitoredServiceKey.WS), eq(ProbeMetricsRecorder.ACTION_CONNECT), anyLong());
    }

    @Test
    void createClient_reportsConnectLatency() throws Exception {
        try (WsClient client = factory.createClient(AuthCmd.token("test-token"))) {
            assertClientConnected(client);
        }

        verify(reporter).reportLatency(eq("wsConnect"), anyLong());
    }

    @Test
    void createClient_timeout_abortsTheAttempt() throws Exception {
        try (ServerSocket silentServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            ReflectionTestUtils.setField(factory, "baseUrl", "ws://localhost:" + silentServer.getLocalPort());
            ReflectionTestUtils.setField(factory, "requestTimeoutMs", 300);

            assertThatThrownBy(() -> factory.createClient(AuthCmd.token("test-token")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("Failed to establish WS session within 300 ms");

            // a leaked attempt would keep this connection open and could still complete the handshake later
            try (Socket accepted = silentServer.accept()) {
                accepted.setSoTimeout(2000);
                accepted.getInputStream().readAllBytes();
            }
        }
    }

    @Test
    void createClient_sendsAuthCmdAsFirstMessage() throws Exception {
        try (WsClient client = factory.createClient(AuthCmd.apiKey("my-api-key"))) {
            String first = server.awaitMessage();

            assertThat(JacksonUtil.fromString(first, CmdsWrapper.class).getAuthCmd().getApiKey()).isEqualTo("my-api-key");
        }
    }

    @Test
    void createClient_rejectedHandshake_reportsTheReason() throws Exception {
        try (ServerSocket rejectingServer = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Thread.ofVirtual().start(() -> {
                try (Socket accepted = rejectingServer.accept()) {
                    accepted.getOutputStream().write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n".getBytes());
                    accepted.getInputStream().readAllBytes();
                } catch (IOException ignored) {
                }
            });
            ReflectionTestUtils.setField(factory, "baseUrl", "ws://localhost:" + rejectingServer.getLocalPort());

            assertThatThrownBy(() -> factory.createClient(AuthCmd.token("test-token")))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Failed to establish WS session - WebSocket closed")
                    .hasMessageContaining("401");
        }
    }

    @Test
    void createClient_connectFails_closesTheClient() throws Exception {
        WsClient client = spy(new WsClient(new URI("ws://localhost:" + server.getPort() + "/api/ws"), 3000));
        doReturn(false).when(client).connectBlocking(anyLong(), any());
        WsClientFactory spyFactory = spy(factory);
        doReturn(client).when(spyFactory).newWsClient(any());

        assertThatThrownBy(() -> spyFactory.createClient(AuthCmd.token("test-token")))
                .isInstanceOf(IllegalStateException.class);

        verify(client).close();
    }

    @Test
    void createClient_wss_usesDefaultTrustStore() throws Exception {
        ReflectionTestUtils.setField(factory, "baseUrl", "wss://localhost:" + server.getPort());
        WsClient client = mock(WsClient.class);
        doReturn(true).when(client).connectBlocking(anyLong(), any());
        WsClientFactory spyFactory = spy(factory);
        doReturn(client).when(spyFactory).newWsClient(any());

        spyFactory.createClient(AuthCmd.token("test-token"));

        verify(client, never()).setSocketFactory(any());
    }

    @Test
    void createClient_authenticateFails_closesTheClient() throws Exception {
        WsClient client = spy(new WsClient(new URI("ws://localhost:" + server.getPort() + "/api/ws"), 3000));
        doThrow(new WsClient.ClosedException("closed")).when(client).authenticate(any());
        WsClientFactory spyFactory = spy(factory);
        doReturn(client).when(spyFactory).newWsClient(any());

        assertThatThrownBy(() -> spyFactory.createClient(AuthCmd.token("test-token")))
                .isInstanceOf(WsClient.ClosedException.class);

        verify(client).close();
    }

    private static void assertClientConnected(WsClient client) {
        if (!client.isOpen()) {
            throw new AssertionError("expected the WS client to be connected");
        }
    }

}
