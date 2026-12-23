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
package org.thingsboard.monitoring.metrics;

import io.micrometer.core.instrument.Tags;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.TimeUnit;

@Component
@Slf4j
public class OtlpSamples {

    // Bound the backlog during a collector outage, retaining the most recent results.
    static final int CAPACITY = 10_000;
    private final ArrayDeque<Sample> pending = new ArrayDeque<>();
    private long lastTimestamp;
    private boolean dropping;

    record Sample(String name, NumberDataPoint point) {}

    synchronized void record(String name, Tags tags, double value) {
        lastTimestamp = Math.max(lastTimestamp + 1, TimeUnit.MILLISECONDS.toNanos(System.currentTimeMillis()));
        var point = NumberDataPoint.newBuilder().setTimeUnixNano(lastTimestamp).setAsDouble(value);
        tags.forEach(tag -> point.addAttributes(KeyValue.newBuilder().setKey(tag.getKey())
                .setValue(AnyValue.newBuilder().setStringValue(tag.getValue()))));
        if (pending.size() == CAPACITY) {
            if (!dropping) {
                log.warn("OTLP backlog reached {} samples, dropping oldest results", CAPACITY);
                dropping = true;
            }
            pending.removeFirst();
        }
        pending.addLast(new Sample(name, point.build()));
    }

    synchronized List<Sample> snapshot() {
        return List.copyOf(pending);
    }

    synchronized void acknowledge(long throughTimestamp) {
        while (!pending.isEmpty() && pending.getFirst().point().getTimeUnixNano() <= throughTimestamp) {
            pending.removeFirst();
        }
        dropping = false;
    }

}
