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

import com.google.common.collect.Sets;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.thingsboard.monitoring.client.TbClient;
import org.thingsboard.monitoring.client.WsClient;
import org.thingsboard.monitoring.client.WsClientFactory;
import org.thingsboard.monitoring.config.MonitoringConfig;
import org.thingsboard.monitoring.config.MonitoringTarget;
import org.thingsboard.monitoring.data.Latencies;
import org.thingsboard.monitoring.data.MonitoredServiceKey;
import org.thingsboard.monitoring.data.ServiceFailureException;
import org.thingsboard.monitoring.data.cmd.AuthCmd;
import org.thingsboard.monitoring.data.notification.ShortNameProvider;
import org.thingsboard.monitoring.metrics.ProbeMetricsRecorder;
import org.thingsboard.monitoring.util.TbStopWatch;
import org.thingsboard.server.common.data.EntityType;
import org.thingsboard.server.common.data.query.EntityData;
import org.thingsboard.server.common.data.query.EntityDataPageLink;
import org.thingsboard.server.common.data.query.EntityDataQuery;
import org.thingsboard.server.common.data.query.EntityDataSortOrder;
import org.thingsboard.server.common.data.query.EntityKey;
import org.thingsboard.server.common.data.query.EntityKeyType;
import org.thingsboard.server.common.data.query.EntityListFilter;
import org.thingsboard.server.common.data.query.TsValue;

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.UnknownHostException;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.thingsboard.monitoring.service.BaseHealthChecker.TEST_CF_TELEMETRY_KEY;
import static org.thingsboard.monitoring.service.BaseHealthChecker.TEST_TELEMETRY_KEY;

@Slf4j
public abstract class BaseMonitoringService<C extends MonitoringConfig<T>, T extends MonitoringTarget> {

    @Autowired(required = false)
    private List<C> configs;
    private final List<BaseHealthChecker<C, T>> healthCheckers = new LinkedList<>();
    private final List<UUID> devices = new LinkedList<>();
    private boolean apiKeyWsUnsupported;

    @Autowired
    private TbClient tbClient;
    @Autowired
    private WsClientFactory wsClientFactory;
    @Autowired
    private TbStopWatch stopWatch;
    @Autowired
    private MonitoringReporter reporter;
    @Autowired
    private ProbeMetricsRecorder probeMetricsRecorder;
    @Autowired
    protected ApplicationContext applicationContext;

    @Value("${monitoring.edqs.enabled:false}")
    private boolean checkEdqs;
    @Value("${monitoring.calculated_fields.enabled:true}")
    protected boolean checkCalculatedFields;

    public void init() {
        if (configs == null || configs.isEmpty()) {
            return;
        }

        configs.forEach(config -> {
            config.getTargets().forEach(target -> {
                BaseHealthChecker<C, T> healthChecker = initHealthChecker(target, config);
                healthCheckers.add(healthChecker);

                if (target.isCheckDomainIps()) {
                    getAssociatedUrls(target.getBaseUrl()).forEach(url -> {
                        healthChecker.getAssociates().put(url, initHealthChecker(createTarget(url), config));
                    });
                }
            });
        });
    }

    private BaseHealthChecker<C, T> initHealthChecker(T target, C config) {
        BaseHealthChecker<C, T> healthChecker = (BaseHealthChecker<C, T>) createHealthChecker(config, target);
        log.info("Initializing {} for {}", healthChecker.getClass().getSimpleName(), target.getBaseUrl());
        healthChecker.initialize();
        devices.add(target.getDeviceId());
        return healthChecker;
    }

    public final void runChecks() {
        if (healthCheckers.isEmpty()) {
            return;
        }
        // how many healthCheckers completed check() this cycle - so an unexpected failure partway
        // through the loop below only clears the ones not yet reached, not everyone's fresh data
        int checkedCount = 0;
        try {
            log.info("Starting {}", getName());
            probeMetricsRecorder.startCycle();
            probeMetricsRecorder.recordHeartbeat();

            boolean apiKeyMode = tbClient.getAuthMode() == TbClient.AuthMode.API_KEY;
            String loginServiceKey = apiKeyMode ? MonitoredServiceKey.API_KEY_CHECK : MonitoredServiceKey.LOGIN;
            String loginJwt = null;
            boolean loginSuccess = false;
            try {
                stopWatch.start();
                if (apiKeyMode) {
                    tbClient.requireUser();
                } else {
                    loginJwt = tbClient.logIn();
                }
                long loginLatencyNanos = stopWatch.getTime();
                reporter.reportLatency(Latencies.LOG_IN, loginLatencyNanos);
                probeMetricsRecorder.recordActionDuration(loginServiceKey, ProbeMetricsRecorder.ACTION_REQUEST, loginLatencyNanos);
                reporter.serviceIsOk(loginServiceKey);
                loginSuccess = true;
            } catch (Exception e) {
                reporter.serviceFailure(loginServiceKey, e);
                probeMetricsRecorder.removeActionDuration(loginServiceKey, ProbeMetricsRecorder.ACTION_REQUEST);
                // WS and transport checks never ran this cycle - clear their gauges instead of
                // leaving last cycle's value stale, then fall back to the WS-independent signal
                probeMetricsRecorder.removeProbe(MonitoredServiceKey.WS, ProbeMetricsRecorder.Removal.STALE_THIS_CYCLE);
                fallBackToAcceptedChecks();
                return;
            } finally {
                probeMetricsRecorder.recordProbe(loginServiceKey, loginSuccess);
            }

            WsSession wsSession;
            try {
                wsSession = openWsSession(apiKeyMode, loginJwt);
            } catch (ServiceFailureException e) {
                reporter.serviceFailure(e.getServiceKey(), e);
                if (MonitoredServiceKey.WS_SUBSCRIBE.equals(e.getServiceKey())) {
                    reporter.serviceIsOk(MonitoredServiceKey.WS_CONNECT);
                } else if (MonitoredServiceKey.WS_CONNECT.equals(e.getServiceKey())) {
                    probeMetricsRecorder.removeActionDuration(MonitoredServiceKey.WS, ProbeMetricsRecorder.ACTION_CONNECT);
                }
                probeMetricsRecorder.removeActionDuration(MonitoredServiceKey.WS, ProbeMetricsRecorder.ACTION_SUBSCRIBE);
                probeMetricsRecorder.recordProbe(MonitoredServiceKey.WS, false);
                fallBackToAcceptedChecks();
                return;
            }
            reporter.serviceIsOk(MonitoredServiceKey.WS_CONNECT);
            reporter.reportLatency(Latencies.WS_SUBSCRIBE, wsSession.subscribeLatencyNanos());
            probeMetricsRecorder.recordActionDuration(MonitoredServiceKey.WS, ProbeMetricsRecorder.ACTION_SUBSCRIBE, wsSession.subscribeLatencyNanos());
            reporter.serviceIsOk(MonitoredServiceKey.WS_SUBSCRIBE);
            probeMetricsRecorder.recordProbe(MonitoredServiceKey.WS, true);

            try (WsClient ws = wsSession.client()) {
                for (BaseHealthChecker<C, T> healthChecker : healthCheckers) {
                    check(healthChecker, ws);
                    checkedCount++;
                }
            }

            if (checkEdqs) {
                try {
                    stopWatch.start();
                    checkEdqs();
                    reporter.reportLatency(Latencies.EDQS_QUERY, stopWatch.getTime());
                    reporter.serviceIsOk(MonitoredServiceKey.EDQS);
                } catch (ServiceFailureException e) {
                    reporter.serviceFailure(e.getServiceKey(), e);
                    return;
                } catch (Exception e) {
                    reporter.serviceFailure(MonitoredServiceKey.EDQS, e);
                    return;
                }
            }

            reporter.reportLatencies();
            reporter.serviceIsOk(MonitoredServiceKey.GENERAL);
            log.debug("Finished {}", getName());
        } catch (ServiceFailureException e) {
            reporter.serviceFailure(e.getServiceKey(), e);
            // clear only the healthCheckers this cycle didn't get to - the ones before checkedCount
            // already have fresh data this cycle and must not be wiped
            clearUncheckedProbeMetrics(checkedCount);
            clearUncheckedAcceptedMetrics(checkedCount);
        } catch (Throwable error) {
            clearUncheckedProbeMetrics(checkedCount);
            clearUncheckedAcceptedMetrics(checkedCount);
            try {
                reporter.serviceFailure(MonitoredServiceKey.GENERAL, error);
            } catch (Throwable reportError) {
                log.error("Error occurred during service failure reporting", reportError);
            }
        }
    }

    private void check(BaseHealthChecker<C, T> healthChecker, WsClient wsClient) throws Exception {
        healthChecker.check(wsClient);
        clearAcceptedMetricsFor(healthChecker);

        T target = healthChecker.getTarget();
        if (target.isCheckDomainIps()) {
            // its own key, not GENERAL - GENERAL's serviceIsOk() still fires at the end of a cycle
            // that reached this point, which would immediately flap a real, persistent DNS failure
            // back to "recovered" even though it never actually cleared
            Object reconciliationKey = new ReconciliationFailureKey(healthChecker.getCachedInfo());
            try {
                reconcileAssociates(healthChecker, target);
                reporter.serviceIsOk(reconciliationKey);
            } catch (Exception e) {
                // check() above already recorded this cycle's data - a reconciliation failure
                // must not look like a failure of the probe itself, so it's reported under its
                // own key rather than the target's info
                reporter.serviceFailure(reconciliationKey, e);
                log.warn("Failed to reconcile associate IPs for {}", target.getBaseUrl(), e);
            }
        }
    }

    private record ReconciliationFailureKey(Object delegate) implements ShortNameProvider {
        @Override
        public String getShortName() {
            String base = delegate instanceof ShortNameProvider provider ? provider.getShortName() : String.valueOf(delegate);
            return base + " (DNS)";
        }

        @Override
        public String toString() {
            return delegate + " (DNS)";
        }
    }

    private void reconcileAssociates(BaseHealthChecker<C, T> healthChecker, T target) throws Exception {
        Set<String> associatedUrls = getAssociatedUrls(target.getBaseUrl());
        Map<String, BaseHealthChecker<C, T>> associates = healthChecker.getAssociates();
        Set<String> prevAssociatedUrls = new HashSet<>(associates.keySet());

        boolean changed = false;
        for (String url : associatedUrls) {
            if (!prevAssociatedUrls.contains(url)) {
                BaseHealthChecker<C, T> associate = initHealthChecker(createTarget(url), healthChecker.getConfig());
                associates.put(url, associate);
                changed = true;
            }
        }
        for (String url : prevAssociatedUrls) {
            if (!associatedUrls.contains(url)) {
                BaseHealthChecker<C, T> retiredAssociate = associates.get(url);
                // remove the metric before stopHealthChecker(), which can throw and skip everything after it
                probeMetricsRecorder.removeProbe(retiredAssociate.getCachedInfo(), ProbeMetricsRecorder.Removal.PERMANENT);
                probeMetricsRecorder.removeAcceptedProbe(retiredAssociate.getCachedInfo(), ProbeMetricsRecorder.Removal.PERMANENT);
                stopHealthChecker(retiredAssociate);
                associates.remove(url);
                changed = true;
            }
        }
        if (changed) {
            log.info("Updated IPs for {}: {} (old list: {})", target.getBaseUrl(), associatedUrls, prevAssociatedUrls);
        }
    }

    private void checkEdqs() {
        if (devices.isEmpty()) {
            return;
        }
        // Scoped to exactly the devices this instance monitors, rather than an EntityTypeFilter over
        // every device in the tenant - on a tenant not dedicated to monitoring, a type-wide query
        // would mean a full (and possibly paginated) scan just to confirm a handful of devices exist.
        EntityListFilter entityListFilter = new EntityListFilter();
        entityListFilter.setEntityType(EntityType.DEVICE);
        entityListFilter.setEntityList(devices.stream().map(UUID::toString).toList());
        EntityDataPageLink pageLink = new EntityDataPageLink(devices.size(), 0, null, new EntityDataSortOrder(new EntityKey(EntityKeyType.ENTITY_FIELD, "name")));
        EntityDataQuery entityDataQuery = new EntityDataQuery(entityListFilter, pageLink,
                List.of(new EntityKey(EntityKeyType.ENTITY_FIELD, "name"), new EntityKey(EntityKeyType.ENTITY_FIELD, "type")),
                List.of(new EntityKey(EntityKeyType.TIME_SERIES, TEST_TELEMETRY_KEY)),
                Collections.emptyList());
        List<EntityData> data = tbClient.findEntityDataByQuery(entityDataQuery).getData();

        Set<UUID> foundDevices = data.stream()
                .map(entityData -> entityData.getEntityId().getId())
                .collect(Collectors.toSet());
        Set<UUID> missing = Sets.difference(new HashSet<>(devices), foundDevices);
        if (!missing.isEmpty()) {
            throw new ServiceFailureException(MonitoredServiceKey.EDQS, "Missing devices in the response: " + missing);
        }

        data.forEach(entityData -> {
            Map<String, TsValue> values = new HashMap<>(entityData.getLatest().get(EntityKeyType.ENTITY_FIELD));
            values.putAll(entityData.getLatest().get(EntityKeyType.TIME_SERIES));

            Stream.of("name", "type", TEST_TELEMETRY_KEY).forEach(key -> {
                TsValue value = values.get(key);
                if (value == null || StringUtils.isBlank(value.getValue())) {
                    throw new ServiceFailureException(MonitoredServiceKey.EDQS, "Missing " + key + " for device " + entityData.getEntityId());
                }
            });
        });
    }

    @Value("${monitoring.dns_resolution_timeout_ms}")
    private long dnsResolutionTimeoutMs;

    // InetAddress.getAllByName() isn't interruptible, so a hung resolver leaves its thread blocked
    // forever even after the timeout below gives up on it. A dedicated pool keeps that blast radius
    // local to DNS lookups instead of pinning threads in the shared ForkJoinPool.commonPool(), which
    // every other unrelated CompletableFuture in the JVM (including this app's own) also draws from.
    private static final ExecutorService DNS_RESOLUTION_EXECUTOR = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "dns-resolution");
        t.setDaemon(true);
        return t;
    });

    @SneakyThrows
    private Set<String> getAssociatedUrls(String baseUrl) {
        URI url = new URI(baseUrl);
        InetAddress[] addresses = resolveWithTimeout(url.getHost(), dnsResolutionTimeoutMs);
        return Arrays.stream(addresses)
                .map(InetAddress::getHostAddress)
                .map(ip -> {
                    try {
                        return new URI(url.getScheme(), null, ip, url.getPort(), "", null, null).toString();
                    } catch (URISyntaxException e) {
                        throw new RuntimeException(e);
                    }
                })
                .collect(Collectors.toSet());
    }

    static InetAddress[] resolveWithTimeout(String host, long timeoutMs) {
        return resolveWithTimeout(host, timeoutMs, () -> resolveHost(host));
    }

    // resolver is a separate parameter (rather than always resolveHost(host)) so the timeout branch
    // itself is directly testable with a short timeout against a deliberately slow supplier, instead
    // of waiting on a real DNS hang
    @SneakyThrows
    static InetAddress[] resolveWithTimeout(String host, long timeoutMs, Supplier<InetAddress[]> resolver) {
        try {
            return CompletableFuture.supplyAsync(resolver, DNS_RESOLUTION_EXECUTOR)
                    .get(timeoutMs, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new ServiceFailureException(MonitoredServiceKey.GENERAL,
                    "DNS resolution for " + host + " timed out after " + timeoutMs + " ms");
        } catch (ExecutionException e) {
            throw e.getCause();
        }
    }

    private static InetAddress[] resolveHost(String host) {
        try {
            return InetAddress.getAllByName(host);
        } catch (UnknownHostException e) {
            throw new CompletionException(e);
        }
    }

    private List<String> getTestTelemetryKeys() {
        return checkCalculatedFields ? List.of(TEST_TELEMETRY_KEY, TEST_CF_TELEMETRY_KEY) : List.of(TEST_TELEMETRY_KEY);
    }

    // shared by the login/WS-connect/WS-subscribe failure branches: none of the healthCheckers ran
    // this cycle, so their regular probe gauges go stale and the WS-independent accepted fallback
    // takes over instead (covers both transport and integration health checkers - this method runs
    // for either subclass, not just TransportsMonitoringService)
    private void fallBackToAcceptedChecks() {
        clearUncheckedProbeMetrics(0);
        checkAllAccepted();
    }

    private void clearUncheckedProbeMetrics(int fromIndex) {
        healthCheckers.subList(fromIndex, healthCheckers.size()).forEach(this::clearProbeMetricsFor);
    }

    private void clearProbeMetricsFor(BaseHealthChecker<C, T> healthChecker) {
        probeMetricsRecorder.removeProbe(healthChecker.getCachedInfo(), ProbeMetricsRecorder.Removal.STALE_THIS_CYCLE);
        healthChecker.getAssociates().values().forEach(this::clearProbeMetricsFor);
    }

    private void clearUncheckedAcceptedMetrics(int fromIndex) {
        healthCheckers.subList(fromIndex, healthCheckers.size()).forEach(this::clearAcceptedMetricsFor);
    }

    private void clearAcceptedMetricsFor(BaseHealthChecker<C, T> healthChecker) {
        probeMetricsRecorder.removeAcceptedProbe(healthChecker.getCachedInfo(), ProbeMetricsRecorder.Removal.STALE_THIS_CYCLE);
        healthChecker.getAssociates().values().forEach(this::clearAcceptedMetricsFor);
    }

    // always runs regardless of OTLP/Prometheus export; deliberately serial (see freshThisCycle)
    private void checkAllAccepted() {
        healthCheckers.forEach(healthChecker -> healthChecker.checkAccepted());
    }

    private void stopHealthChecker(BaseHealthChecker<C, T> healthChecker) throws Exception {
        healthChecker.destroyClient();
        devices.remove(healthChecker.getTarget().getDeviceId());
        log.info("Stopped {} for {}", healthChecker.getClass().getSimpleName(), healthChecker.getTarget().getBaseUrl());
    }

    protected abstract BaseHealthChecker<?, ?> createHealthChecker(C config, T target);

    protected abstract T createTarget(String baseUrl);

    protected abstract String getName();

    private record WsSession(WsClient client, long subscribeLatencyNanos) {}

    // API key mode: authenticate WS with the key itself and, only if the server rejects its payload
    // (pre-4.4, remembered for later cycles), use a JWT instead; if the server closes on that JWT, it is
    // likely a dead cached one, so mint a fresh one and try once more
    private WsSession openWsSession(boolean apiKeyMode, String loginJwt) {
        if (!apiKeyMode) {
            return connectAndSubscribe(AuthCmd.token(loginJwt));
        }
        ServiceFailureException apiKeyFailure = null;
        if (!apiKeyWsUnsupported) {
            try {
                return connectAndSubscribe(tbClient.apiKeyAuthCmd());
            } catch (ServiceFailureException e) {
                if (!(e.getCause() instanceof WsClient.ClosedException closed) || !closed.isInvalidPayload()) {
                    throw e;
                }
                apiKeyFailure = e;
                apiKeyWsUnsupported = true;
                log.info("Server closed the WS on the API key as an invalid payload, authenticating WS with a JWT from now on");
            }
        }
        ServiceFailureException jwtFailure = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return connectWithJwt();
            } catch (ServiceFailureException e) {
                jwtFailure = e;
                if (attempt == 1 || !(e.getCause() instanceof WsClient.ClosedException)) {
                    break;
                }
                tbClient.clearImpersonatedJwt();
            }
        }
        throw apiKeyFailure == null ? jwtFailure : fallbackFailure(jwtFailure.getServiceKey(), apiKeyFailure, jwtFailure);
    }

    private WsSession connectWithJwt() {
        String jwt;
        try {
            jwt = tbClient.getImpersonatedJwt();
        } catch (Exception e) {
            throw new ServiceFailureException(MonitoredServiceKey.WS_CONNECT, e);
        }
        return connectAndSubscribe(AuthCmd.token(jwt));
    }

    private static ServiceFailureException fallbackFailure(Object serviceKey, Exception apiKeyFailure, Exception jwtFailure) {
        ServiceFailureException failure = new ServiceFailureException(serviceKey, "WS auth with the API key failed ("
                + apiKeyFailure.getMessage() + "), then the JWT fallback failed (" + jwtFailure.getMessage() + ")");
        failure.initCause(jwtFailure);
        failure.addSuppressed(apiKeyFailure);
        return failure;
    }

    private WsSession connectAndSubscribe(AuthCmd authCmd) {
        String stage = MonitoredServiceKey.WS_CONNECT;
        WsClient client = null;
        try {
            client = wsClientFactory.createClient(authCmd);
            stage = MonitoredServiceKey.WS_SUBSCRIBE;
            stopWatch.start();
            client.subscribeForTelemetry(devices, getTestTelemetryKeys()).waitForReply();
            return new WsSession(client, stopWatch.getTime());
        } catch (Exception e) {
            if (client != null) {
                client.close();
            }
            throw new ServiceFailureException(stage, e);
        }
    }

}
