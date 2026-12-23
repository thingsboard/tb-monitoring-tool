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
import io.opentelemetry.proto.common.v1.KeyValue;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

// Marked on every real probe write; the OTLP sender exports a dirty metric once, then clears it.
// Its own bean so the recorder and the sender (built into the registry the recorder needs) do not depend on each other.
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

    // both builders must produce the same shape: metric name, then "key=value" per tag, sorted by key
    static List<String> key(String metricName, Tags tags) {
        List<String> key = new ArrayList<>();
        key.add(metricName);
        tags.stream().sorted(Comparator.comparing(Tag::getKey)).forEach(t -> key.add(t.getKey() + "=" + t.getValue()));
        return key;
    }

    static List<String> key(String metricName, List<KeyValue> attributes) {
        List<String> key = new ArrayList<>();
        key.add(metricName);
        attributes.stream().sorted(Comparator.comparing(KeyValue::getKey))
                .forEach(kv -> key.add(kv.getKey() + "=" + kv.getValue().getStringValue()));
        return key;
    }

}
