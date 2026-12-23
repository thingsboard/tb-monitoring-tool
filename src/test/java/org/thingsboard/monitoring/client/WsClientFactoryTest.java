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

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.AppenderBase;
import org.java_websocket.server.SSLParametersWebSocketServerFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.data.MonitoredServiceKey;
import org.thingsboard.monitoring.data.cmd.AuthCmd;
import org.thingsboard.monitoring.data.cmd.CmdsWrapper;
import org.thingsboard.monitoring.metrics.ProbeMetricsRecorder;
import org.thingsboard.monitoring.service.MonitoringReporter;
import org.thingsboard.monitoring.util.TbStopWatch;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.thingsboard.monitoring.util.TestCertificates.selfSignedCert;

// The only place WS "connect" duration is recorded - exercised against a real embedded WS server
// rather than mocked, since WsClient.connectBlocking() is a real network call this factory owns.
class WsClientFactoryTest {

    private RecordingWsServer server;
    private WsClientFactory factory;
    private MonitoringReporter reporter;
    private ProbeMetricsRecorder probeMetricsRecorder;
    private SSLContext previousDefaultSslContext;

    @BeforeEach
    void setUp() {
        reporter = mock(MonitoringReporter.class);
        probeMetricsRecorder = mock(ProbeMetricsRecorder.class);
        factory = new WsClientFactory(reporter, probeMetricsRecorder, new TbStopWatch());
        ReflectionTestUtils.setField(factory, "requestTimeoutMs", 3000);
    }

    @AfterEach
    void tearDown() throws Exception {
        try {
            if (server != null) {
                server.stop();
            }
        } finally {
            if (previousDefaultSslContext != null) {
                SSLContext.setDefault(previousDefaultSslContext);
            }
        }
    }

    @Test
    void createClient_recordsConnectStageDuration() throws Exception {
        startServer();
        try (WsClient client = factory.createClient(AuthCmd.token("test-token"))) {
            assertClientConnected(client);
        }

        verify(probeMetricsRecorder).recordActionDuration(eq(MonitoredServiceKey.WS), eq(ProbeMetricsRecorder.ACTION_CONNECT), anyLong());
    }

    @Test
    void createClient_reportsConnectLatency() throws Exception {
        startServer();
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
        startServer();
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
        startServer();
        WsClient client = spy(new WsClient(new URI("ws://localhost:" + server.getPort() + "/api/ws"), 3000));
        doReturn(false).when(client).connectBlocking(anyLong(), any());
        WsClientFactory spyFactory = spy(factory);
        doReturn(client).when(spyFactory).newWsClient(any());

        assertThatThrownBy(() -> spyFactory.createClient(AuthCmd.token("test-token")))
                .isInstanceOf(IllegalStateException.class);

        verify(client).close();
    }

    @Test
    void createClient_wss_sendsTokenWhenCertificateIsTrustedAndHostnameMatches() throws Exception {
        trustOnly(startTlsServer("localhost"));

        try (WsClient client = factory.createClient(AuthCmd.token("test-token"))) {
            assertClientConnected(client);
            assertThat(JacksonUtil.fromString(server.awaitMessage(), CmdsWrapper.class).getAuthCmd().getToken())
                    .isEqualTo("test-token");
        }
    }

    @Test
    void createClient_wss_rejectsUntrustedCertificateBeforeSendingToken() throws Exception {
        startTlsServer("localhost");
        trustOnly(selfSignedCert(newEcKeyPair(), "SHA256withECDSA", "other.example.com"));

        assertWssRejected();
    }

    @Test
    void createClient_wss_rejectsMismatchedHostnameBeforeSendingToken() throws Exception {
        trustOnly(startTlsServer("other.example.com"));

        assertWssRejected();
    }

    @Test
    void createClient_authenticateFails_closesTheClient() throws Exception {
        startServer();
        WsClient client = spy(new WsClient(new URI("ws://localhost:" + server.getPort() + "/api/ws"), 3000));
        doThrow(new WsClient.ClosedException("closed")).when(client).authenticate(any());
        WsClientFactory spyFactory = spy(factory);
        doReturn(client).when(spyFactory).newWsClient(any());

        assertThatThrownBy(() -> spyFactory.createClient(AuthCmd.token("test-token")))
                .isInstanceOf(WsClient.ClosedException.class);

        verify(client).close();
    }

    private void startServer() throws InterruptedException {
        server = new RecordingWsServer();
        startServer("ws");
    }

    private X509Certificate startTlsServer(String dnsName) throws Exception {
        KeyPair keyPair = newEcKeyPair();
        X509Certificate certificate = selfSignedCert(keyPair, "SHA256withECDSA", dnsName);
        KeyStore keyStore = KeyStore.getInstance("PKCS12");
        keyStore.load(null, null);
        char[] password = "changeit".toCharArray();
        keyStore.setKeyEntry("server", keyPair.getPrivate(), password, new X509Certificate[]{certificate});
        KeyManagerFactory keyManager = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keyManager.init(keyStore, password);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(keyManager.getKeyManagers(), null, null);

        server = new RecordingWsServer();
        SSLParameters parameters = sslContext.getDefaultSSLParameters();
        // Java-WebSocket 1.5.6's test server intermittently stalls during TLS 1.3 handshakes.
        parameters.setProtocols(new String[]{"TLSv1.2"});
        server.setWebSocketFactory(new SSLParametersWebSocketServerFactory(sslContext, parameters));
        startServer("wss");
        return certificate;
    }

    private void startServer(String scheme) throws InterruptedException {
        server.start();
        server.awaitStart();
        ReflectionTestUtils.setField(factory, "baseUrl", scheme + "://localhost:" + server.getPort());
    }

    private static KeyPair newEcKeyPair() throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
        generator.initialize(256);
        return generator.generateKeyPair();
    }

    private void trustOnly(X509Certificate certificate) throws Exception {
        KeyStore trustStore = KeyStore.getInstance("PKCS12");
        trustStore.load(null, null);
        trustStore.setCertificateEntry("trusted", certificate);
        TrustManagerFactory trustManager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trustManager.init(trustStore);
        SSLContext sslContext = SSLContext.getInstance("TLS");
        sslContext.init(null, trustManager.getTrustManagers(), null);
        previousDefaultSslContext = SSLContext.getDefault();
        SSLContext.setDefault(sslContext);
    }

    private void assertWssRejected() throws Exception {
        // Java-WebSocket reports TLS failures via onError without putting the cause in the close reason.
        Logger logger = (Logger) LoggerFactory.getLogger(WsClient.class);
        CompletableFuture<Void> handshakeFailed = new CompletableFuture<>();
        AppenderBase<ILoggingEvent> appender = new AppenderBase<>() {
            @Override
            protected void append(ILoggingEvent event) {
                IThrowableProxy error = event.getThrowableProxy();
                if (error != null && error.getClassName().equals(SSLHandshakeException.class.getName())) {
                    handshakeFailed.complete(null);
                }
            }
        };
        appender.start();
        logger.addAppender(appender);
        try {
            assertThatThrownBy(() -> factory.createClient(AuthCmd.token("test-token")).close())
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageStartingWith("Failed to establish WS session - WebSocket closed");
            handshakeFailed.get(3, TimeUnit.SECONDS);
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
        assertThat(server.hasReceivedMessages()).isFalse();
    }

    private static void assertClientConnected(WsClient client) {
        if (!client.isOpen()) {
            throw new AssertionError("expected the WS client to be connected");
        }
    }

}
