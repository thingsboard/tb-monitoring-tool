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

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.thingsboard.monitoring.client.TbClient;
import org.thingsboard.monitoring.data.notification.ApiKeyExpiryWarningNotification;
import org.thingsboard.monitoring.notification.NotificationService;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.id.UserId;
import org.thingsboard.server.common.data.page.PageData;
import org.thingsboard.server.common.data.page.PageLink;
import org.thingsboard.server.common.data.pat.ApiKeyInfo;

import java.time.Duration;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.TimeUnit;

@Component
@RequiredArgsConstructor
@Slf4j
public class ApiKeyExpiryMonitoringService {

    private final TbClient tbClient;
    private final NotificationService notificationService;

    @Value("${monitoring.rest.api_key_description:}")
    private String apiKeyDescription;
    @Value("${monitoring.rest.api_key_expiry_warning_days:7}")
    private int warningDays;

    @PostConstruct
    private void validateConfig() {
        if (tbClient.getAuthMode() == TbClient.AuthMode.API_KEY && !enabled()) {
            log.warn("monitoring.rest.api_key_description is not set - API key expiry monitoring is disabled");
        }
    }

    private boolean enabled() {
        return tbClient.getAuthMode() == TbClient.AuthMode.API_KEY && StringUtils.isNotBlank(apiKeyDescription);
    }

    @Scheduled(initialDelay = 1, fixedDelay = 24 * 60, timeUnit = TimeUnit.MINUTES)
    void checkApiKeyExpiry() {
        if (!enabled()) {
            return;
        }
        try {
            Optional<User> user = tbClient.getUser();
            if (user.isEmpty()) {
                log.warn("Failed to check API key expiry: could not resolve the current user");
                return;
            }
            resolveMonitoredApiKey(user.get().getId()).ifPresent(this::notifyIfExpiringOrExpired);
        } catch (HttpClientErrorException.Unauthorized e) {
            // the key also authenticates this call, so real expiry shows up as a 401, never as isExpired() below
            notificationService.sendNotification(ApiKeyExpiryWarningNotification.expired(apiKeyDescription));
        } catch (Exception e) {
            log.warn("Failed to check API key expiry", e);
        }
    }

    // descriptions aren't unique: among enabled exact matches take the one closest to expiring (never-expiring last)
    private Optional<ApiKeyInfo> resolveMonitoredApiKey(UserId userId) {
        // 1000 bounds any realistic key count per user - no pagination
        PageData<ApiKeyInfo> page = tbClient.getUserApiKeys(userId, new PageLink(1000, 0, apiKeyDescription));
        List<ApiKeyInfo> matches = page.getData().stream()
                .filter(key -> key.isEnabled() && apiKeyDescription.equals(key.getDescription()))
                .toList();
        if (matches.isEmpty()) {
            log.warn("No enabled API key with description '{}' - cannot check expiry", apiKeyDescription);
            return Optional.empty();
        }
        if (matches.size() > 1) {
            log.warn("Found {} enabled API keys with description '{}' - using the one closest to expiring", matches.size(), apiKeyDescription);
        }
        return matches.stream()
                .min(Comparator.comparingLong(key -> key.getExpirationTime() == 0 ? Long.MAX_VALUE : key.getExpirationTime()));
    }

    private void notifyIfExpiringOrExpired(ApiKeyInfo apiKeyInfo) {
        if (apiKeyInfo.isExpired()) {
            notificationService.sendNotification(ApiKeyExpiryWarningNotification.expired(apiKeyDescription));
            return;
        }
        if (apiKeyInfo.getExpirationTime() == 0) {
            return;
        }
        long millisLeft = apiKeyInfo.getExpirationTime() - System.currentTimeMillis();
        long daysLeft = Math.ceilDiv(millisLeft, Duration.ofDays(1).toMillis());
        if (daysLeft > warningDays) {
            return;
        }
        // ceilDiv rounds up, so daysLeft == 1 may mean minutes left - don't say "1 day"
        if (daysLeft <= 1) {
            notificationService.sendNotification(ApiKeyExpiryWarningNotification.expiringWithinADay(apiKeyDescription));
        } else {
            notificationService.sendNotification(ApiKeyExpiryWarningNotification.expiringIn(apiKeyDescription, daysLeft));
        }
    }

}
