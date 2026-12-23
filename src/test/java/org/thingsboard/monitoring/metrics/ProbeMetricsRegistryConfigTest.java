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

import com.sun.net.httpserver.HttpServer;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.composite.CompositeMeterRegistry;
import io.micrometer.registry.otlp.OtlpMeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import io.opentelemetry.proto.collector.metrics.v1.ExportMetricsServiceRequest;
import io.opentelemetry.proto.metrics.v1.Metric;
import io.opentelemetry.proto.metrics.v1.NumberDataPoint;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.thingsboard.monitoring.config.integration.IntegrationInfo;
import org.thingsboard.monitoring.config.integration.IntegrationType;
import org.thingsboard.monitoring.data.MonitoredServiceKey;
import org.thingsboard.monitoring.service.MonitoringReporter;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

public class ProbeMetricsRegistryConfigTest {

    private final ProbeMetricsRegistryConfig config = new ProbeMetricsRegistryConfig();
    private final MonitoringReporter reporter = mock(MonitoringReporter.class);
    private final OtlpSamples samples = new OtlpSamples();
    private MeterRegistry registry;
    private HttpServer fakeCollector;

    @AfterEach
    public void tearDown() {
        if (registry != null) {
            registry.close(); // stops the OtlpMeterRegistry's publisher thread, if one was created
        }
        config.shutdown(); // stops the Prometheus HttpServer, if one was started
        if (fakeCollector != null) {
            fakeCollector.stop(0);
        }
    }

    private OtlpMeterRegistry otlpRegistryOf(MeterRegistry composite) {
        return (OtlpMeterRegistry) ((CompositeMeterRegistry) composite).getRegistries().stream()
                .filter(OtlpMeterRegistry.class::isInstance).findFirst().orElseThrow();
    }

    // reads back the OS-assigned ephemeral port (bound via port 0), rather than depending on any
    // fixed port being free on the machine running the tests
    private int boundPrometheusPort() {
        HttpServer server = (HttpServer) ReflectionTestUtils.getField(config, "prometheusServer");
        return server.getAddress().getPort();
    }

    // named locals for otlpAlertingEnabled/prometheusEnabled, not adjacent positional literals, so a
    // future ProbeMetricsProperties field reorder can't silently transpose them here without a
    // compile error
    private MeterRegistry probeMeterRegistry(boolean otlpEnabled, String otlpEndpoint, long otlpStepMs,
                                              boolean otlpAlertingEnabled, boolean prometheusEnabled,
                                              int prometheusPort, String prometheusBindAddress) throws IOException {
        ProbeMetricsProperties properties = new ProbeMetricsProperties();
        properties.getOtlp().setEnabled(otlpEnabled);
        properties.getOtlp().setEndpoint(otlpEndpoint);
        properties.getOtlp().setStepMs(otlpStepMs);
        properties.getOtlp().setAlertingEnabled(otlpAlertingEnabled);
        properties.getPrometheus().setEnabled(prometheusEnabled);
        properties.getPrometheus().setPort(prometheusPort);
        properties.getPrometheus().setBindAddress(prometheusBindAddress);
        return config.probeMeterRegistry(properties, reporter, samples);
    }

    @Test
    public void whenBothDisabled_registryHasNoChildren() throws IOException {
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(false, "http://localhost:4318/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        assertThat(registry).isInstanceOf(CompositeMeterRegistry.class);
        assertThat(((CompositeMeterRegistry) registry).getRegistries()).isEmpty();
    }

    @Test
    public void whenOtlpEnabled_compositeContainsOtlpRegistry() throws IOException {
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:4318/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        assertThat(((CompositeMeterRegistry) registry).getRegistries())
                .hasOnlyElementsOfType(OtlpMeterRegistry.class);
    }

    @Test
    public void whenBothEnabled_compositeContainsBothOtlpAndPrometheusRegistries() throws IOException {
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = true;
        registry = probeMeterRegistry(true, "http://localhost:4318/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");

        assertThat(((CompositeMeterRegistry) registry).getRegistries())
                .hasSize(2)
                .anyMatch(OtlpMeterRegistry.class::isInstance)
                .anyMatch(PrometheusMeterRegistry.class::isInstance);
    }

    @Test
    public void whenPrometheusEnabled_metricsEndpointServesScrapeOutput() throws Exception {
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = true;
        registry = probeMeterRegistry(false, "http://localhost:4318/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        assertThat(((CompositeMeterRegistry) registry).getRegistries())
                .hasOnlyElementsOfType(PrometheusMeterRegistry.class);

        registry.counter("test_probe_metrics_registry_counter").increment();

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + boundPrometheusPort() + "/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("test_probe_metrics_registry_counter");
    }

    @Test
    public void whenBindAddressConfigured_metricsEndpointStillServesOnThatAddress() throws Exception {
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = true;
        registry = probeMeterRegistry(false, "http://localhost:4318/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "127.0.0.1");

        registry.counter("test_probe_metrics_registry_counter").increment();

        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + boundPrometheusPort() + "/metrics")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("test_probe_metrics_registry_counter");
    }

    @Test
    public void otlpEnabled_prometheusBindFails_propagatesExceptionInsteadOfSilentlyDegrading() throws IOException {
        // grab a port so the Prometheus HttpServer bind is guaranteed to fail, exercising the
        // partial-failure cleanup path (composite.close() on the already-added OTLP registry)
        HttpServer portHolder = HttpServer.create(new InetSocketAddress(0), 0);
        portHolder.start();
        try {
            int heldPort = portHolder.getAddress().getPort();
            boolean otlpAlertingEnabled = false;
            boolean prometheusEnabled = true;
            assertThatThrownBy(() -> probeMeterRegistry(true, "http://localhost:4318/v1/metrics", 60000, otlpAlertingEnabled,
                    prometheusEnabled, heldPort, "0.0.0.0"))
                    .isInstanceOf(IOException.class);
        } finally {
            portHolder.stop(0);
        }
    }

    @Test
    public void otlpAlertingDisabled_pushFailure_neverReportsToReporter() throws IOException {
        // port 1 is not listening - the push is guaranteed to fail
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:1/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        registry.counter("test_counter").increment(); // publish() has nothing to send otherwise

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        verifyNoInteractions(reporter);
    }

    @Test
    public void otlpAlertingEnabled_pushFailure_reportsServiceFailure() throws IOException {
        boolean otlpAlertingEnabled = true;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:1/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        registry.counter("test_counter").increment(); // publish() has nothing to send otherwise

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        verify(reporter).serviceFailure(eq(MonitoredServiceKey.OTLP_EXPORT), any());
    }

    @Test
    public void otlpAlertingEnabled_firstPushSucceeds_neverReportsServiceIsOk() throws Exception {
        // nothing had failed yet, so reporting "OK" here would just spam a log line/notification on
        // every single successful push (every step_ms, forever) for no reason
        fakeCollector = HttpServer.create(new InetSocketAddress(0), 0);
        fakeCollector.createContext("/v1/metrics", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        fakeCollector.start();

        boolean otlpAlertingEnabled = true;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:" + fakeCollector.getAddress().getPort() + "/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        registry.counter("test_counter").increment(); // publish() has nothing to send otherwise

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        verify(reporter, never()).serviceIsOk(any());
    }

    @Test
    public void otlpAlertingEnabled_pushSucceedsAfterAFailure_reportsServiceIsOk() throws IOException {
        // same sender instance throughout: first nothing is listening on the port (fails), then a
        // fake collector is started on that exact port (succeeds) - unlike the first-push test above,
        // this failure must flip serviceIsOk back on for the very next successful push
        int port;
        try (var probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        boolean otlpAlertingEnabled = true;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:" + port + "/v1/metrics", 60000, otlpAlertingEnabled,
                prometheusEnabled, 0, "0.0.0.0");
        Object otlpRegistry = otlpRegistryOf(registry);

        registry.counter("test_counter").increment();
        ReflectionTestUtils.invokeMethod(otlpRegistry, "publish"); // nothing listening on `port` yet - fails
        verify(reporter).serviceFailure(eq(MonitoredServiceKey.OTLP_EXPORT), any());

        fakeCollector = HttpServer.create(new InetSocketAddress(port), 0);
        fakeCollector.createContext("/v1/metrics", exchange -> {
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        fakeCollector.start();
        registry.counter("test_counter").increment();
        ReflectionTestUtils.invokeMethod(otlpRegistry, "publish"); // now succeeds

        verify(reporter).serviceIsOk(MonitoredServiceKey.OTLP_EXPORT);
    }

    private static List<NumberDataPoint> points(ExportMetricsServiceRequest request) {
        return request.getResourceMetricsList().stream()
                .flatMap(rm -> rm.getScopeMetricsList().stream())
                .flatMap(sm -> sm.getMetricsList().stream())
                .filter(Metric::hasGauge)
                .flatMap(m -> m.getGauge().getDataPointsList().stream())
                .toList();
    }

    private ProbeMetricsRecorder recorder() throws IOException {
        ProbeMetricsProperties properties = new ProbeMetricsProperties();
        properties.getOtlp().setEnabled(true);
        properties.getOtlp().setEndpoint("http://localhost:" + fakeCollector.getAddress().getPort() + "/v1/metrics");
        properties.getOtlp().setStepMs(60000);
        registry = config.probeMeterRegistry(properties, reporter, samples);
        return new ProbeMetricsRecorder(registry, samples, properties, "acme.example.com",
                "https://acme.example.com", "wss://acme.example.com", "acme-cluster-1");
    }

    private HttpServer startFakeCollector(List<ExportMetricsServiceRequest> received, int port) throws IOException {
        return startFakeCollector(received, port, request -> 200);
    }

    private HttpServer startFakeCollector(List<ExportMetricsServiceRequest> received, int port,
                                          ToIntFunction<ExportMetricsServiceRequest> status) throws IOException {
        HttpServer collector = HttpServer.create(new InetSocketAddress(port), 0);
        collector.createContext("/v1/metrics", exchange -> {
            var request = ExportMetricsServiceRequest.parseFrom(exchange.getRequestBody().readAllBytes());
            received.add(request);
            exchange.sendResponseHeaders(status.applyAsInt(request), -1);
            exchange.close();
        });
        collector.start();
        return collector;
    }

    @Test
    public void fullBacklog_fitsOneMiBCollectorAndDrainsInOrder() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, 0, request -> request.getSerializedSize() > 1024 * 1024 ? 413 : 200);
        ProbeMetricsRecorder recorder = recorder();
        for (int i = 0; i < OtlpSamples.CAPACITY; i++) {
            recorder.recordProbe(MonitoredServiceKey.LOGIN, i % 2 == 0);
        }
        var expected = samples.snapshot().stream().map(OtlpSamples.Sample::point).toList();

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        assertThat(received).hasSizeGreaterThan(1).allMatch(request -> request.getSerializedSize() <= 1024 * 1024);
        assertThat(received).flatExtracting(ProbeMetricsRegistryConfigTest::points).containsExactlyElementsOf(expected);
        assertThat(samples.snapshot()).isEmpty();
    }

    @Test
    public void oversizedPush_splitsAndRetriesOnlyUnsentSamplesAfterPartialFailure() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, 0, request -> {
            if (points(request).size() > 2) {
                return 413;
            }
            return received.size() == 3 ? 503 : 200;
        });
        ProbeMetricsRecorder recorder = recorder();
        registry.counter("test_counter").increment();
        for (int i = 0; i < 4; i++) {
            recorder.recordProbe(MonitoredServiceKey.LOGIN, i % 2 == 0);
        }
        var expected = samples.snapshot();

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        assertThat(received).extracting(request -> points(request).size()).containsExactly(4, 2, 2);
        assertThat(points(received.get(1))).containsExactly(expected.get(0).point(), expected.get(1).point());
        assertThat(received.get(1).getResourceMetrics(0).getScopeMetrics(0).getMetricsList()).anyMatch(Metric::hasSum);
        assertThat(received.get(2).getResourceMetrics(0).getScopeMetrics(0).getMetricsList()).noneMatch(Metric::hasSum);
        assertThat(samples.snapshot()).containsExactly(expected.get(2), expected.get(3));

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        assertThat(points(received.getLast())).containsExactly(expected.get(2).point(), expected.get(3).point());
        assertThat(samples.snapshot()).isEmpty();
    }

    @Test
    public void mixedGauges_keepTheirNamesValuesAndTags() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, 0);
        ProbeMetricsRecorder recorder = recorder();
        recorder.recordProbe(MonitoredServiceKey.LOGIN, true);
        recorder.recordActionDuration(MonitoredServiceKey.LOGIN, "request", 12_500_000L);
        recorder.recordHeartbeat();
        double heartbeat = registry.get("tb_monitoring_last_run_timestamp_seconds").gauge().value();

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        var metrics = received.getFirst().getResourceMetrics(0).getScopeMetrics(0).getMetricsList();
        assertThat(metrics).extracting(Metric::getName)
                .containsExactlyInAnyOrder("probe_success", "probe_duration_ms", "tb_monitoring_last_run_timestamp_seconds");
        Map<String, NumberDataPoint> gauges = metrics.stream().collect(Collectors.toMap(Metric::getName, metric -> {
            assertThat(metric.getGauge().getDataPointsCount()).isOne();
            return metric.getGauge().getDataPoints(0);
        }));
        var login = Map.of("domain", "acme.example.com", "label", "acme-cluster-1", "check", "login",
                "endpoint", "acme.example.com:443/api/auth/login", "kind", "probe");
        assertThat(gauges.get("probe_success").getAsDouble()).isEqualTo(1);
        assertThat(tags(gauges.get("probe_success"))).isEqualTo(login);
        assertThat(gauges.get("probe_duration_ms").getAsDouble()).isEqualTo(12.5);
        assertThat(tags(gauges.get("probe_duration_ms"))).containsAllEntriesOf(login).containsEntry("action", "request").hasSize(6);
        assertThat(gauges.get("tb_monitoring_last_run_timestamp_seconds").getAsDouble()).isEqualTo(heartbeat);
        assertThat(tags(gauges.get("tb_monitoring_last_run_timestamp_seconds")))
                .isEqualTo(Map.of("domain", "acme.example.com", "label", "acme-cluster-1"));
    }

    private static Map<String, String> tags(NumberDataPoint point) {
        return point.getAttributesList().stream().collect(Collectors.toMap(tag -> tag.getKey(), tag -> tag.getValue().getStringValue()));
    }

    @Test
    public void failureAndRecoveryBetweenPushes_keepBothValuesAndTimestamps() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, 0);
        ProbeMetricsRecorder recorder = recorder();

        recorder.recordProbe(MonitoredServiceKey.LOGIN, false);
        recorder.recordProbe(MonitoredServiceKey.LOGIN, true);
        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        var points = points(received.getFirst());
        assertThat(points).extracting(NumberDataPoint::getAsDouble).containsExactly(0d, 1d);
        assertThat(points.getFirst().getTimeUnixNano()).isPositive().isLessThan(points.getLast().getTimeUnixNano());
    }

    @Test
    public void failureRecordedDuringSend_isIncludedInNextPush() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = HttpServer.create(new InetSocketAddress(0), 0);
        ProbeMetricsRecorder recorder = recorder();
        fakeCollector.createContext("/v1/metrics", exchange -> {
            received.add(ExportMetricsServiceRequest.parseFrom(exchange.getRequestBody().readAllBytes()));
            if (received.size() == 1) {
                recorder.recordProbe(MonitoredServiceKey.LOGIN, false);
            }
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });
        fakeCollector.start();

        recorder.recordProbe(MonitoredServiceKey.LOGIN, true);
        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");
        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        assertThat(points(received.getFirst())).extracting(NumberDataPoint::getAsDouble).containsExactly(1d);
        assertThat(points(received.getLast())).extracting(NumberDataPoint::getAsDouble).containsExactly(0d);
    }

    @Test
    public void collectorOutage_retainsMostRecentSamples() {
        for (int i = 0; i <= OtlpSamples.CAPACITY; i++) {
            samples.record("test_probe_gauge", Tags.empty(), i);
        }

        var pending = samples.snapshot();
        assertThat(pending).hasSize(OtlpSamples.CAPACITY);
        assertThat(pending.getFirst().point().getAsDouble()).isEqualTo(1);
        assertThat(pending.getLast().point().getAsDouble()).isEqualTo(OtlpSamples.CAPACITY);
    }

    @Test
    public void failedPush_retriesOriginalSampleAlongsideNewResults() throws Exception {
        // same pattern as otlpAlertingEnabled_pushSucceedsAfterAFailure_reportsServiceIsOk: nothing
        // listening on the port yet, so the first publish fails before a collector ever exists
        int port;
        try (var probe = new java.net.ServerSocket(0)) {
            port = probe.getLocalPort();
        }
        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:" + port + "/v1/metrics", 60000,
                otlpAlertingEnabled, prometheusEnabled, 0, "0.0.0.0");
        Object otlpRegistry = otlpRegistryOf(registry);
        registry.gauge("test_probe_gauge", 1d);
        samples.record("test_probe_gauge", Tags.empty(), 0d);
        long timestamp = samples.snapshot().getFirst().point().getTimeUnixNano();
        ReflectionTestUtils.invokeMethod(otlpRegistry, "publish");

        samples.record("test_probe_gauge", Tags.empty(), 1d);
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, port);
        ReflectionTestUtils.invokeMethod(otlpRegistry, "publish"); // now succeeds

        assertThat(received).hasSize(1);
        var points = points(received.getFirst());
        assertThat(points).extracting(NumberDataPoint::getAsDouble).containsExactly(0d, 1d);
        assertThat(points.getFirst().getTimeUnixNano()).isEqualTo(timestamp);
        assertThat(samples.snapshot()).isEmpty();
    }

    @Test
    public void repeatedValue_onlyResendsTheTargetCheckedAgain() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, 0);
        ProbeMetricsRecorder recorder = recorder();
        var first = new IntegrationInfo(IntegrationType.HTTP, "https://first.example.com");
        var second = new IntegrationInfo(IntegrationType.HTTP, "https://second.example.com");

        recorder.recordProbe(first, true);
        recorder.recordProbe(second, true);
        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");
        recorder.recordProbe(second, true);
        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");
        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        assertThat(received).hasSize(3);
        assertThat(points(received.get(0))).hasSize(2);
        assertThat(points(received.get(1))).singleElement().satisfies(point ->
                assertThat(point.getAttributesList()).filteredOn(tag -> tag.getKey().equals("endpoint"))
                        .extracting(tag -> tag.getValue().getStringValue()).containsExactly("second.example.com:443"));
        assertThat(points(received.get(2))).isEmpty();
    }

    @Test
    public void nonGaugeMetrics_passThrough() throws Exception {
        List<ExportMetricsServiceRequest> received = new CopyOnWriteArrayList<>();
        fakeCollector = startFakeCollector(received, 0);

        boolean otlpAlertingEnabled = false;
        boolean prometheusEnabled = false;
        registry = probeMeterRegistry(true, "http://localhost:" + fakeCollector.getAddress().getPort() + "/v1/metrics",
                60000, otlpAlertingEnabled, prometheusEnabled, 0, "0.0.0.0");
        registry.counter("test_counter").increment();

        ReflectionTestUtils.invokeMethod(otlpRegistryOf(registry), "publish");

        assertThat(received).hasSize(1);
        assertThat(received.get(0).getResourceMetricsList().stream()
                .flatMap(rm -> rm.getScopeMetricsList().stream())
                .flatMap(sm -> sm.getMetricsList().stream())
                .filter(m -> !m.hasGauge())
                .map(Metric::getName)).anyMatch(name -> name.contains("test_counter"));
    }

}
