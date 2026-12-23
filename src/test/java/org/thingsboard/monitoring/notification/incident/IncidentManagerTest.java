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
package org.thingsboard.monitoring.notification.incident;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.thingsboard.monitoring.data.notification.AffectedService;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class IncidentManagerTest {

    private RecordingTransport transport;
    private IncidentManager manager;

    @BeforeEach
    void setUp() {
        transport = new RecordingTransport();
        manager = new IncidentManager(transport, 3600L, 0L, "tbqa", false);
    }

    @AfterEach
    void tearDown() {
        manager.shutdown();
    }

    @Test
    void formatDurationRendersMinutesAndHours() {
        assertThat(IncidentManager.formatDuration(Duration.ofSeconds(30))).isEqualTo("0m");
        assertThat(IncidentManager.formatDuration(Duration.ofMinutes(5))).isEqualTo("5m");
        assertThat(IncidentManager.formatDuration(Duration.ofMinutes(59))).isEqualTo("59m");
        assertThat(IncidentManager.formatDuration(Duration.ofMinutes(60))).isEqualTo("1h");
        assertThat(IncidentManager.formatDuration(Duration.ofMinutes(75))).isEqualTo("1h15m");
        assertThat(IncidentManager.formatDuration(Duration.ofMinutes(120))).isEqualTo("2h");
    }

    @Test
    void firstFailureOpensIncidentAndPostsHeaderAndReply() {
        manager.sendAlert("CoAP failure message",
                List.of(AffectedService.failing("CoAP", 1)));

        assertThat(transport.incidents).hasSize(1);
        assertThat(transport.incidents.get(0)).contains(":rotating_light:").contains(":red_circle: CoAP (1)");
        assertThat(transport.replies).hasSize(1);
        assertThat(transport.replies.get(0).text()).isEqualTo("CoAP failure message");
    }

    @Test
    void firstAlertWithNoStructuredAffectedServicesStillOpensIncident() {
        // regression test: an empty affectedServices list (e.g. a Notification that doesn't
        // override getAffectedServices()) used to be treated the same as "everything recovered"
        // and silently dropped instead of opening an incident.
        manager.sendAlert("Generic incident message", List.of());

        assertThat(transport.incidents).hasSize(1);
        assertThat(transport.replies).hasSize(1);
        assertThat(transport.replies.get(0).text()).isEqualTo("Generic incident message");
    }

    @Test
    void isolatedRecoveryWithoutActiveIncidentIsIgnored() {
        manager.sendAlert("Login is OK",
                List.of(AffectedService.recovered("Login")));

        assertThat(transport.incidents).isEmpty();
        assertThat(transport.replies).isEmpty();
        assertThat(transport.updates).isEmpty();
    }

    @Test
    void subsequentFailureUpdatesHeaderAndPostsReply() {
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        manager.sendAlert("CoAP repeat", List.of(AffectedService.failing("CoAP", 3)));

        assertThat(transport.incidents).hasSize(1);
        assertThat(transport.replies).hasSize(2);
        assertThat(transport.updates).hasSize(1);
        assertThat(transport.updates.get(0).text()).contains(":red_circle: CoAP (3)");
    }

    @Test
    void recoveryAfterFailureMovesServiceToGreenAndKeepsFailureCount() {
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 4)));
        manager.sendAlert("CoAP is OK", List.of(AffectedService.recovered("CoAP")));

        assertThat(transport.updates).hasSize(1);
        String updated = transport.updates.get(0).text();
        assertThat(updated).contains(":large_green_circle: CoAP (4)").doesNotContain(":red_circle:");
    }

    @Test
    void highLatencyIsTrackedAsYellow() {
        manager.sendAlert("high latency",
                List.of(AffectedService.highLatency("logInLatency")));

        assertThat(transport.incidents.get(0)).contains(":large_yellow_circle: logInLatency");
    }

    @Test
    void repeatingSameFailureCountDoesNotTriggerRedundantUpdate() {
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 3)));
        manager.sendAlert("CoAP still failing", List.of(AffectedService.failing("CoAP", 3)));

        assertThat(transport.updates).isEmpty();
        assertThat(transport.replies).hasSize(2);
    }

    @Test
    void fullLifecycleStartFailRecoverResolve() {
        manager.sendAlert("Login failure", List.of(AffectedService.failing("Login", 1)));
        manager.sendAlert("WS failure", List.of(AffectedService.failing("WS Connect", 1)));
        manager.sendAlert("Login is OK", List.of(AffectedService.recovered("Login")));

        assertThat(transport.incidents).hasSize(1);

        manager.resolveIncident();

        assertThat(transport.updates).last()
                .extracting(RecordingTransport.Message::text)
                .asString()
                .contains(":white_check_mark:")
                .contains(":red_circle: WS Connect")
                .contains(":large_green_circle: Login (1)");
    }

    @Test
    void messagesIncludeConfiguredPrefixInBothOngoingAndResolvedText() {
        // guards the appendPrefix() extraction shared by buildOngoingMessageText() and
        // buildResolutionMessage() - both must keep applying the configured prefix identically
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        manager.resolveIncident();

        assertThat(transport.incidents.get(0)).contains("*tbqa*");
        assertThat(transport.updates).last()
                .extracting(RecordingTransport.Message::text)
                .asString()
                .contains("*tbqa*");
    }

    @Test
    void resolveWithoutActiveIncidentIsNoOp() {
        manager.resolveIncident();
        assertThat(transport.updates).isEmpty();
    }

    @Test
    void doesNotAutoResolveWhileServicesAreStillFailing() throws Exception {
        manager.shutdown();
        transport = new RecordingTransport();
        manager = new IncidentManager(transport, 1L, 0L, "tbqa", false);

        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        Thread.sleep(1500);

        assertThat(transport.updates)
                .extracting(RecordingTransport.Message::text)
                .noneMatch(t -> t.contains(":white_check_mark:"));

        manager.sendAlert("CoAP is OK", List.of(AffectedService.recovered("CoAP")));
        Thread.sleep(1500);

        assertThat(transport.updates)
                .extracting(RecordingTransport.Message::text)
                .anyMatch(t -> t.contains(":white_check_mark:"));
    }

    @Test
    void repostMovesIncidentToNewMessageAndThread() {
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        manager.repostIncident();

        assertThat(transport.incidents).hasSize(2);
        assertThat(transport.incidents.get(1)).contains(":rotating_light:").contains(":red_circle: CoAP (1)");
        assertThat(transport.updates).containsExactly(new RecordingTransport.Message("thread-1",
                transport.incidents.get(1) + " | continued in a new message :arrow_down:"));

        manager.sendAlert("CoAP repeat", List.of(AffectedService.failing("CoAP", 2)));
        manager.resolveIncident();

        assertThat(transport.replies).last().extracting(RecordingTransport.Message::threadId).isEqualTo("thread-2");
        assertThat(transport.updates.subList(1, transport.updates.size()))
                .extracting(RecordingTransport.Message::threadId)
                .containsOnly("thread-2");
        assertThat(transport.updates).last()
                .extracting(RecordingTransport.Message::text)
                .asString()
                .contains(":white_check_mark:");
    }

    @Test
    void failedRepostKeepsCurrentThread() {
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        transport.failPosts = true;
        manager.repostIncident();
        transport.failPosts = false;
        manager.sendAlert("CoAP repeat", List.of(AffectedService.failing("CoAP", 1)));

        assertThat(transport.incidents).hasSize(1);
        assertThat(transport.updates).isEmpty();
        assertThat(transport.replies).extracting(RecordingTransport.Message::threadId).containsOnly("thread-1");
    }

    @Test
    void repostSkippedWhileWaitingToAutoResolve() {
        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        manager.sendAlert("CoAP is OK", List.of(AffectedService.recovered("CoAP")));
        manager.repostIncident();

        assertThat(transport.incidents).hasSize(1);
    }

    @Test
    void repostRunsOnScheduleUntilResolved() throws Exception {
        manager.shutdown();
        transport = new RecordingTransport();
        manager = new IncidentManager(transport, 3600L, 1L, "tbqa", false);

        manager.sendAlert("CoAP failure", List.of(AffectedService.failing("CoAP", 1)));
        Thread.sleep(1500);
        manager.resolveIncident();
        assertThat(transport.incidents).hasSize(2);

        // An uncancelled timer from the first incident would repost this one ~0.5s in, before its own 1s tick.
        manager.sendAlert("WS failure", List.of(AffectedService.failing("WS Connect", 1)));
        Thread.sleep(700);
        assertThat(transport.incidents).hasSize(3);
    }

    private static class RecordingTransport implements IncidentTransport {
        private final AtomicInteger threadCounter = new AtomicInteger();
        final java.util.List<String> incidents = new java.util.ArrayList<>();
        final java.util.List<Message> replies = new java.util.ArrayList<>();
        final java.util.List<Message> updates = new java.util.ArrayList<>();
        volatile boolean failPosts;

        @Override
        public String postIncident(String text) {
            if (failPosts) {
                throw new RuntimeException("post failed");
            }
            incidents.add(text);
            return "thread-" + threadCounter.incrementAndGet();
        }

        @Override
        public void postThreadReply(String threadId, String text) {
            replies.add(new Message(threadId, text));
        }

        @Override
        public void updateIncident(String threadId, String text) {
            updates.add(new Message(threadId, text));
        }

        record Message(String threadId, String text) {}
    }
}
