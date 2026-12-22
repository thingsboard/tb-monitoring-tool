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
package org.thingsboard.monitoring.util;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class MqttUtilsTest {

    @Test
    void roundsDownToWholeSeconds() {
        assertThat(MqttUtils.connectionTimeoutSeconds(4500)).isEqualTo(4);
    }

    @Test
    void neverReturnsZeroForASubSecondTimeout() {
        // Paho treats connectionTimeout=0 as "wait indefinitely", not "fail fast" - a sub-second
        // request_timeout_ms must not truncate to 0 via integer division.
        assertThat(MqttUtils.connectionTimeoutSeconds(500)).isEqualTo(1);
    }

    @Test
    void neverReturnsZeroForZeroInput() {
        assertThat(MqttUtils.connectionTimeoutSeconds(0)).isEqualTo(1);
    }

    @Test
    void messageCarriesPayloadAndQos() {
        var message = MqttUtils.message("hello", 1);

        assertThat(new String(message.getPayload())).isEqualTo("hello");
        assertThat(message.getQos()).isEqualTo(1);
    }

    @Test
    void closeForcibly_closesEvenIfDisconnectFails() throws Exception {
        MqttClient client = mock(MqttClient.class);
        MqttException disconnectError = new MqttException(MqttException.REASON_CODE_CLIENT_EXCEPTION);
        doThrow(disconnectError).when(client).disconnectForcibly(0, 4000);

        assertThatThrownBy(() -> MqttUtils.closeForcibly(client, 4000)).isSameAs(disconnectError);

        verify(client).close();
    }

}
