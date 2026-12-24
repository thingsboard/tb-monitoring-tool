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
package org.thingsboard.monitoring;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.thingsboard.common.util.ThingsBoardExecutors;

import java.util.concurrent.ScheduledExecutorService;

@Configuration
public class MonitoringSchedulerConfig {

    // destroyMethod = "": the application shuts this down itself, and the inferred close() would block shutdown on a pending cycle
    @Bean(destroyMethod = "")
    public ScheduledExecutorService monitoringScheduler() {
        return ThingsBoardExecutors.newSingleThreadScheduledExecutor("monitoring");
    }

    // without a TaskScheduler bean, Spring runs @Scheduled tasks on the monitoring executor above (and Boot skips its own)
    @Bean
    public TaskScheduler taskScheduler() {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setThreadNamePrefix("scheduling-");
        return scheduler;
    }

}
