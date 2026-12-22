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
package org.thingsboard.monitoring.client;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.data.cmd.AuthCmd;
import org.thingsboard.monitoring.util.RestTemplateUtils;
import org.thingsboard.rest.client.RestClient;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.id.AssetId;
import org.thingsboard.server.common.data.id.DashboardId;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

@Component
@Slf4j
public class TbClient extends RestClient {

    public enum AuthMode {LOGIN, API_KEY}

    private final AuthMode authMode;
    private final String apiKey;
    private final String username;
    private final String password;

    private static final long JWT_REFRESH_MARGIN_MS = Duration.ofMinutes(2).toMillis();
    private String wsJwt;
    private long wsJwtExpiresAtMs;

    @Autowired
    public TbClient(@Value("${monitoring.rest.base_url}") String baseUrl,
                    @Value("${monitoring.rest.request_timeout_ms}") int requestTimeoutMs,
                    @Value("${monitoring.rest.api_key:}") String apiKey,
                    @Value("${monitoring.rest.username:}") String username,
                    @Value("${monitoring.rest.password:}") String password) {
        this(baseUrl, requestTimeoutMs, StringUtils.isNotBlank(apiKey), apiKey, username, password);
    }

    private TbClient(String baseUrl, int requestTimeoutMs, boolean useApiKey, String apiKey, String username, String password) {
        super(RestTemplateUtils.build(requestTimeoutMs), baseUrl,
                useApiKey ? AuthType.API_KEY : AuthType.JWT, useApiKey ? apiKey : null);
        this.authMode = useApiKey ? AuthMode.API_KEY : AuthMode.LOGIN;
        this.apiKey = apiKey;
        this.username = username;
        this.password = password;
        if (this.authMode == AuthMode.LOGIN && (StringUtils.isBlank(username) || StringUtils.isBlank(password))) {
            throw new IllegalStateException("monitoring.rest.username and monitoring.rest.password must be set when monitoring.rest.api_key is not");
        }
        log.info("Starting TbClient with auth mode: {}", this.authMode);
    }

    @PostConstruct
    private void init() {
        if (authMode == AuthMode.API_KEY) {
            requireUser();
        } else {
            logIn();
        }
    }

    public AuthMode getAuthMode() {
        return authMode;
    }

    public AuthCmd apiKeyAuthCmd() {
        return AuthCmd.apiKey(apiKey);
    }

    public User requireUser() {
        return getUser().orElseThrow(() -> new IllegalStateException("API key authentication failed - no user returned"));
    }

    public String logIn() {
        login(username, password);
        return getToken();
    }

    // JWT fallback for servers without api-key WS auth (pre-4.4), minted for the key's own user and
    // reused until shortly before it expires
    public String getImpersonatedJwt() {
        if (wsJwt == null || System.currentTimeMillis() >= wsJwtExpiresAtMs - JWT_REFRESH_MARGIN_MS) {
            Optional<JsonNode> tokenInfo = getUserToken(requireUser().getId());
            if (tokenInfo.isEmpty()) {
                throw new IllegalStateException("Failed to obtain a WS token for the API key user - check that token access is enabled for it");
            }
            String jwt = tokenInfo.get().get("token").asText();
            wsJwtExpiresAtMs = jwtExpiryMs(jwt);
            wsJwt = jwt;
        }
        return wsJwt;
    }

    public void clearImpersonatedJwt() {
        wsJwt = null;
    }

    private static long jwtExpiryMs(String jwt) {
        String payload = new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]), StandardCharsets.UTF_8);
        return JacksonUtil.toJsonNode(payload).get("exp").asLong() * 1000;
    }

    // RestClient.baseURL is protected but has no accessor of its own.
    public String getBaseUrl() {
        return baseURL;
    }

    // A dedicated "type": "CE"/"PE" field, put there specifically to answer this question - not a
    // heuristic. Requires auth (any role, including CUSTOMER_USER) but that's already established
    // by the time this is called. The PE RestClient's getSystemInfo() DTO doesn't carry "type", so
    // the endpoint is hit directly here instead.
    public Optional<Edition> getEdition() {
        try {
            JsonNode info = restTemplate.getForObject(baseURL + "/api/system/info", JsonNode.class);
            String type = info != null ? info.path("type").asText("") : "";
            return type.isEmpty() ? Optional.empty() : Optional.of("PE".equalsIgnoreCase(type) ? Edition.PE : Edition.CE);
        } catch (Exception e) {
            log.debug("Failed to fetch /api/system/info", e);
            return Optional.empty();
        }
    }

    // CE-only REST calls, added directly here for CE targets - see PublicSharingService.
    public void assignAssetToPublicCustomer(AssetId assetId) {
        postForPublicCustomer("/api/customer/public/asset/{id}", assetId.getId());
    }

    public void assignDashboardToPublicCustomer(DashboardId dashboardId) {
        postForPublicCustomer("/api/customer/public/dashboard/{id}", dashboardId.getId());
    }

    private void postForPublicCustomer(String path, UUID id) {
        try {
            restTemplate.postForEntity(baseURL + path, null, Void.class, id);
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode() != HttpStatus.NOT_FOUND) {
                throw e;
            }
            // CE always has a public customer - a 404 here means the entity itself is gone, not that
            // the public-customer feature is missing. Silently leaving it non-public would only
            // surface later as a missing public dashboard link, with nothing pointing back to why.
            log.warn("Failed to assign {} to the public customer - got 404 from {}", id, path);
        }
    }

}
