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
package org.thingsboard.monitoring.service.transport.impl;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.monitoring.config.transport.MqttTransportMonitoringConfig;
import org.thingsboard.monitoring.config.transport.TransportMonitoringTarget;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

public class MqttTransportHealthCheckerTest {

    @Test
    public void sendAcceptedTestPayload_alwaysUsesQos1_regardlessOfConfiguredQos() throws Exception {
        MqttTransportMonitoringConfig config = new MqttTransportMonitoringConfig();
        config.setQos(0);
        MqttTransportHealthChecker checker = new MqttTransportHealthChecker(config, new TransportMonitoringTarget());
        MqttClient mqttClient = mock(MqttClient.class);
        ReflectionTestUtils.setField(checker, "mqttClient", mqttClient);

        checker.sendAcceptedTestPayload("{}");

        ArgumentCaptor<MqttMessage> captor = ArgumentCaptor.forClass(MqttMessage.class);
        verify(mqttClient).publish(anyString(), captor.capture());
        assertThat(captor.getValue().getQos()).isEqualTo(1);
    }

    @Test
    public void sendTestPayload_stillUsesConfiguredQos() throws Exception {
        MqttTransportMonitoringConfig config = new MqttTransportMonitoringConfig();
        config.setQos(0);
        MqttTransportHealthChecker checker = new MqttTransportHealthChecker(config, new TransportMonitoringTarget());
        MqttClient mqttClient = mock(MqttClient.class);
        ReflectionTestUtils.setField(checker, "mqttClient", mqttClient);

        checker.sendTestPayload("{}");

        ArgumentCaptor<MqttMessage> captor = ArgumentCaptor.forClass(MqttMessage.class);
        verify(mqttClient).publish(anyString(), captor.capture());
        assertThat(captor.getValue().getQos()).isEqualTo(0);
    }

    // a silently dropped connection still reports isConnected(), so initClient() alone would keep reusing it
    @Test
    public void failedPublish_dropsClientWithoutQuiesce() throws Exception {
        MqttTransportMonitoringConfig config = new MqttTransportMonitoringConfig();
        config.setQos(1);
        config.setRequestTimeoutMs(4000);
        MqttTransportHealthChecker checker = new MqttTransportHealthChecker(config, new TransportMonitoringTarget());
        MqttClient mqttClient = mock(MqttClient.class);
        MqttException timeout = new MqttException(MqttException.REASON_CODE_CLIENT_TIMEOUT);
        doThrow(timeout).when(mqttClient).publish(anyString(), any(MqttMessage.class));
        ReflectionTestUtils.setField(checker, "mqttClient", mqttClient);

        assertThatThrownBy(() -> checker.sendTestPayload("{}")).isSameAs(timeout);

        assertThat(ReflectionTestUtils.getField(checker, "mqttClient")).isNull();
        verify(mqttClient).disconnectForcibly(0, 4000);
        verify(mqttClient).close();
        verify(mqttClient, never()).disconnect();
    }

    @Test
    public void failedPublish_failedCleanup_reportsThePublishError() throws Exception {
        MqttTransportMonitoringConfig config = new MqttTransportMonitoringConfig();
        config.setQos(1);
        config.setRequestTimeoutMs(4000);
        MqttTransportHealthChecker checker = new MqttTransportHealthChecker(config, new TransportMonitoringTarget());
        MqttClient mqttClient = mock(MqttClient.class);
        MqttException timeout = new MqttException(MqttException.REASON_CODE_CLIENT_TIMEOUT);
        MqttException cleanupError = new MqttException(MqttException.REASON_CODE_CLIENT_EXCEPTION);
        doThrow(timeout).when(mqttClient).publish(anyString(), any(MqttMessage.class));
        doThrow(cleanupError).when(mqttClient).disconnectForcibly(0, 4000);
        ReflectionTestUtils.setField(checker, "mqttClient", mqttClient);

        assertThatThrownBy(() -> checker.sendTestPayload("{}")).isSameAs(timeout).hasSuppressedException(cleanupError);

        assertThat(ReflectionTestUtils.getField(checker, "mqttClient")).isNull();
        verify(mqttClient).close();
    }

}
