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

import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Bridges ProbeMetricsRecorder (marks a metric dirty every time a real probe writes a value,
// whether or not that value differs from before) and the OTLP dedup sender in
// ProbeMetricsRegistryConfig (includes a dirty metric in the next export, then clears it - so it
// goes out exactly once per real probe run, not once per step_ms tick). Its own bean with no
// dependencies so neither side has to depend on the other - ProbeMetricsRecorder needs the
// composite MeterRegistry that the OTLP sender is built into, so a direct dependency would cycle.
@Component
public class OtlpDirtyMetrics {

    private final Set<List<String>> dirty = ConcurrentHashMap.newKeySet();

    public void markDirty(String metricName, Tags tags) {
        dirty.add(key(metricName, tags));
    }

    boolean isDirty(List<String> key) {
        return dirty.contains(key);
    }

    void clear(List<String> key) {
        dirty.remove(key);
    }

    // must produce the same List<String> shape as ProbeMetricsRegistryConfig.dataPointKey() (metric
    // name, then each tag as "key=value" sorted by key) - the OTLP sender parses its own already-
    // serialized payload back into protobuf and looks up dirty-ness by this same key, so the two
    // derivations have to agree even though they read from different types (Tags here, KeyValue there)
    private static List<String> key(String metricName, Tags tags) {
        List<String> key = new ArrayList<>();
        key.add(metricName);
        tags.stream().sorted(Comparator.comparing(Tag::getKey)).forEach(t -> key.add(t.getKey() + "=" + t.getValue()));
        return key;
    }

}
