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
 */package org.thingsboard.monitoring;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

public class MonitoringSchedulerConfigTest {

    @Test
    public void startMonitoring_rejectsNonPositiveMonitoringRateBeforeStartingServices() {
        ThingsboardMonitoringApplication application = new ThingsboardMonitoringApplication(
                List.of(), null, null, null, null);

        for (int rate : new int[]{0, -1}) {
            ReflectionTestUtils.setField(application, "monitoringRateMs", rate);
            assertThatThrownBy(application::startMonitoring)
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessage("monitoring.monitoring_rate_ms must be greater than 0");
        }
    }

    @Test
    public void scheduledTasks_doNotRunOnTheMonitoringThread() throws Exception {
        try (AnnotationConfigApplicationContext context =
                     new AnnotationConfigApplicationContext(MonitoringSchedulerConfig.class, SchedulingTestConfig.class)) {
            ScheduledExecutorService monitoring = context.getBean(ScheduledExecutorService.class);
            try {
                String monitoringThread = monitoring.submit(() -> Thread.currentThread().getName()).get(5, TimeUnit.SECONDS);
                String scheduledThread = context.getBean(ScheduledProbe.class).ranOn.get(5, TimeUnit.SECONDS);

                assertThat(scheduledThread).isNotEqualTo(monitoringThread);
            } finally {
                monitoring.shutdownNow(); // the bean is created with destroyMethod = "", so the context won't stop it
            }
        }
    }

    @Configuration
    @EnableScheduling
    static class SchedulingTestConfig {
        @Bean
        ScheduledProbe scheduledProbe() {
            return new ScheduledProbe();
        }
    }

    static class ScheduledProbe {
        final CompletableFuture<String> ranOn = new CompletableFuture<>();

        @Scheduled(initialDelay = 0, fixedDelay = 1000000)
        void run() {
            ranOn.complete(Thread.currentThread().getName());
        }
    }

}
