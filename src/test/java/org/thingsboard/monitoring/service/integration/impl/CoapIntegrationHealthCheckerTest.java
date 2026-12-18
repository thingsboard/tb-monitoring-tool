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
package org.thingsboard.monitoring.service.integration.impl;

import com.fasterxml.jackson.databind.node.ObjectNode;
import org.eclipse.californium.core.CoapClient;
import org.eclipse.californium.core.CoapResource;
import org.eclipse.californium.core.CoapServer;
import org.eclipse.californium.core.coap.CoAP;
import org.eclipse.californium.core.config.CoapConfig;
import org.eclipse.californium.core.network.CoapEndpoint;
import org.eclipse.californium.core.server.resources.CoapExchange;
import org.eclipse.californium.elements.AddressEndpointContext;
import org.eclipse.californium.elements.config.Configuration;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.config.integration.CoapIntegrationMonitoringConfig;
import org.thingsboard.monitoring.config.integration.IntegrationMonitoringTarget;
import org.thingsboard.server.common.data.integration.Integration;

import java.net.DatagramSocket;
import java.net.InetSocketAddress;

import static org.assertj.core.api.Assertions.assertThat;

class CoapIntegrationHealthCheckerTest {

    private CoapServer server;
    private CoapIntegrationHealthChecker checker;
    private volatile String receivedPayload;

    @AfterEach
    void tearDown() throws Exception {
        if (checker != null) {
            checker.destroyClient();
        }
        if (server != null) {
            server.destroy();
        }
    }

    // CoapClient pins requests to the first responder's address - a domain target must follow DNS instead
    @Test
    void resolvesUriPerRequest_insteadOfReusingPinnedAddress() throws Exception {
        CoapConfig.register();
        // plain coap uses Californium's standard config, which otherwise writes Californium3.properties to the working dir
        Configuration.setStandard(Configuration.createStandardWithoutFile());
        server = new CoapServer();
        server.addEndpoint(new CoapEndpoint.Builder().setInetSocketAddress(new InetSocketAddress("127.0.0.1", 0)).build());
        server.add(new CoapResource("i").add(new CoapResource("key") {
            @Override
            public void handlePOST(CoapExchange exchange) {
                receivedPayload = exchange.getRequestText();
                exchange.respond(CoAP.ResponseCode.CREATED);
            }
        }));
        server.start();
        int port = server.getEndpoints().get(0).getAddress().getPort();
        checker = checker("coap://localhost:" + port + "/i/key");
        checker.initClient();
        int unusedPort;
        try (DatagramSocket socket = new DatagramSocket(0)) {
            unusedPort = socket.getLocalPort();
        }
        ((CoapClient) ReflectionTestUtils.getField(checker, "coapClient"))
                .setDestinationContext(new AddressEndpointContext(new InetSocketAddress("127.0.0.1", unusedPort)));

        checker.sendTestPayload("{\"testData\":\"1\"}");

        assertThat(receivedPayload).isEqualTo("{\"testData\":\"1\"}");
    }

    private static CoapIntegrationHealthChecker checker(String coapEndpoint) {
        CoapIntegrationMonitoringConfig config = new CoapIntegrationMonitoringConfig();
        config.setRequestTimeoutMs(2000);
        ObjectNode configuration = JacksonUtil.newObjectNode();
        configuration.set("clientConfiguration", JacksonUtil.newObjectNode().put("coapEndpoint", coapEndpoint));
        Integration integration = new Integration();
        integration.setConfiguration(configuration);
        IntegrationMonitoringTarget target = new IntegrationMonitoringTarget();
        target.setIntegration(integration);
        return new CoapIntegrationHealthChecker(config, target);
    }

}
