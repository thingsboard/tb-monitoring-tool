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
package org.thingsboard.monitoring.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.thingsboard.monitoring.client.TbClient;
import org.thingsboard.monitoring.notification.NotificationService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class MonitoringReporterTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger(MonitoringReporter.class);
    private final ListAppender<ILoggingEvent> logAppender = new ListAppender<>();
    private Level previousLevel;
    private MonitoringReporter reporter;

    @BeforeEach
    void setUp() {
        previousLevel = logger.getLevel();
        logger.setLevel(Level.INFO);
        logAppender.start();
        logger.addAppender(logAppender);
        reporter = new MonitoringReporter(mock(NotificationService.class), mock(TbClient.class), mock(MonitoringEntityService.class));
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(logAppender);
        logger.setLevel(previousLevel);
    }

    // without DEBUG this was never logged, so an exception without a message left nothing to go on
    @Test
    void logsStackTraceOnFirstFailureOfEachStreak() {
        reporter.serviceFailure("CoAP", new IllegalStateException());
        reporter.serviceFailure("CoAP", new IllegalStateException());
        reporter.serviceIsOk("CoAP");
        reporter.serviceFailure("CoAP", new IllegalStateException());

        assertThat(logAppender.list)
                .filteredOn(event -> event.getLevel() == Level.ERROR)
                .extracting(event -> event.getThrowableProxy() != null)
                .containsExactly(true, false, true);
    }

    @Test
    void clearIfFailingSaysNothingWhenNothingFailed() {
        reporter.clearIfFailing("CoAP (accepted)");

        assertThat(logAppender.list).isEmpty();
    }

    @Test
    void clearIfFailingReportsTheRecoveryOnceAfterAFailure() {
        reporter.serviceFailure("CoAP (accepted)", new IllegalStateException("boom"));
        logAppender.list.clear();

        reporter.clearIfFailing("CoAP (accepted)");
        reporter.clearIfFailing("CoAP (accepted)");

        assertThat(logAppender.list).hasSize(1);
        assertThat(logAppender.list.get(0).getFormattedMessage()).endsWith("is OK");
    }

}
