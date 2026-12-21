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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestTemplate;
import org.thingsboard.common.util.JacksonUtil;
import org.thingsboard.monitoring.data.cmd.AuthCmd;
import org.thingsboard.server.common.data.User;
import org.thingsboard.server.common.data.id.AssetId;
import org.thingsboard.server.common.data.id.UserId;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Arrays;
import java.util.Base64;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

// Pins down TbClient.getEdition()'s own parsing/mapping logic - PublicSharingServiceTest only
// stubs this method, so the actual "type" field parsing is otherwise untested. The inherited
// RestClient.restTemplate field is swapped for a plain Mockito mock (rather than binding
// MockRestServiceServer to it) because RestClient wires an auto-login interceptor around it that
// routes through a separate, un-mocked loginRestTemplate - a mock field sidesteps that entirely.
class TbClientTest {

    private static final String SYSTEM_INFO_URL = "http://example.com/api/system/info";

    private TbClient tbClient;
    private RestTemplate restTemplate;

    private static TbClient newClient(String apiKey, String username, String password) {
        return new TbClient("http://example.com", 5000, apiKey, username, password);
    }

    private static TbClient newClient(String apiKey) {
        return newClient(apiKey, "", "");
    }

    @BeforeEach
    void setUp() {
        tbClient = newClient("", "tenant@thingsboard.org", "tenant");
        restTemplate = mock(RestTemplate.class);
        ReflectionTestUtils.setField(tbClient, "restTemplate", restTemplate);
    }

    @Test
    void returnsPeForPeType() {
        when(restTemplate.getForObject(eq(SYSTEM_INFO_URL), eq(JsonNode.class)))
                .thenReturn(JacksonUtil.toJsonNode("{\"type\": \"PE\"}"));

        assertThat(tbClient.getEdition()).contains(Edition.PE);
    }

    @Test
    void isCaseInsensitiveForPeType() {
        when(restTemplate.getForObject(eq(SYSTEM_INFO_URL), eq(JsonNode.class)))
                .thenReturn(JacksonUtil.toJsonNode("{\"type\": \"pe\"}"));

        assertThat(tbClient.getEdition()).contains(Edition.PE);
    }

    @Test
    void returnsCeForAnyNonPeType() {
        when(restTemplate.getForObject(eq(SYSTEM_INFO_URL), eq(JsonNode.class)))
                .thenReturn(JacksonUtil.toJsonNode("{\"type\": \"CE\"}"));

        assertThat(tbClient.getEdition()).contains(Edition.CE);
    }

    @Test
    void returnsCeForAnyUnrecognizedType() {
        // "any non-PE type" means exactly that - not just the literal "CE" value
        when(restTemplate.getForObject(eq(SYSTEM_INFO_URL), eq(JsonNode.class)))
                .thenReturn(JacksonUtil.toJsonNode("{\"type\": \"FOO\"}"));

        assertThat(tbClient.getEdition()).contains(Edition.CE);
    }

    @Test
    void returnsEmptyWhenTypeFieldIsMissing() {
        when(restTemplate.getForObject(eq(SYSTEM_INFO_URL), eq(JsonNode.class)))
                .thenReturn(JacksonUtil.toJsonNode("{}"));

        assertThat(tbClient.getEdition()).isEmpty();
    }

    @Test
    void returnsEmptyWhenRequestFails() {
        when(restTemplate.getForObject(eq(SYSTEM_INFO_URL), eq(JsonNode.class)))
                .thenThrow(new RuntimeException("boom"));

        assertThat(tbClient.getEdition()).isEmpty();
    }

    @Test
    void assignAssetToPublicCustomer_swallows404() {
        // CE always has a public customer, so a 404 here means the asset itself is gone - the call
        // must not blow up the whole provisioning flow over it
        when(restTemplate.postForEntity(eq("http://example.com/api/customer/public/asset/{id}"), eq(null), eq(Void.class), any(UUID.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", null, null, null));

        assertThatCode(() -> tbClient.assignAssetToPublicCustomer(new AssetId(UUID.randomUUID()))).doesNotThrowAnyException();
    }

    @Test
    void assignAssetToPublicCustomer_rethrowsNon404Errors() {
        when(restTemplate.postForEntity(eq("http://example.com/api/customer/public/asset/{id}"), eq(null), eq(Void.class), any(UUID.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.INTERNAL_SERVER_ERROR, "Boom", null, null, null));

        assertThatThrownBy(() -> tbClient.assignAssetToPublicCustomer(new AssetId(UUID.randomUUID())))
                .isInstanceOf(HttpClientErrorException.class);
    }

    @Test
    void loginMode_logInCallsUsernamePasswordLogin() {
        TbClient client = spy(newClient("", "tenant@thingsboard.org", "tenant"));
        doReturn("jwt-token").when(client).getToken();
        doNothing().when(client).login("tenant@thingsboard.org", "tenant");

        String result = client.logIn();

        verify(client).login("tenant@thingsboard.org", "tenant");
        assertThat(result).isEqualTo("jwt-token");
    }

    @Test
    void apiKeyMode_getImpersonatedJwtImpersonatesSelfForJwtNotLogin() {
        String jwt = jwtExpiringIn(Duration.ofHours(2));
        TbClient client = apiKeyClientMinting(jwt);

        String result = client.getImpersonatedJwt();

        verify(client, never()).login(anyString(), anyString());
        verify(client).getUser();
        verify(client).getUserToken(any());
        assertThat(result).isEqualTo(jwt);
    }

    private static String jwtExpiringIn(Duration ttl) {
        String payload = "{\"exp\":" + (System.currentTimeMillis() + ttl.toMillis()) / 1000 + "}";
        return "header." + Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8)) + ".sig";
    }

    private static TbClient apiKeyClient() {
        return spy(newClient("my-api-key"));
    }

    private static TbClient apiKeyClientWithUser() {
        TbClient client = apiKeyClient();
        User user = mock(User.class);
        doReturn(new UserId(UUID.randomUUID())).when(user).getId();
        doReturn(Optional.of(user)).when(client).getUser();
        return client;
    }

    private static TbClient apiKeyClientMinting(String... jwts) {
        TbClient client = apiKeyClientWithUser();
        Object[] rest = Arrays.stream(jwts).skip(1).map(TbClientTest::tokenResponse).toArray();
        doReturn(tokenResponse(jwts[0]), rest).when(client).getUserToken(any());
        return client;
    }

    private static Optional<JsonNode> tokenResponse(String jwt) {
        return Optional.of(JacksonUtil.toJsonNode("{\"token\": \"" + jwt + "\"}"));
    }

    @Test
    void apiKeyMode_getImpersonatedJwt_reusesJwtUntilNearExpiry() {
        String first = jwtExpiringIn(Duration.ofHours(2));
        TbClient client = apiKeyClientMinting(first, jwtExpiringIn(Duration.ofHours(3)));

        assertThat(client.getImpersonatedJwt()).isEqualTo(first);
        assertThat(client.getImpersonatedJwt()).isEqualTo(first);

        verify(client, times(1)).getUserToken(any());
    }

    @Test
    void apiKeyMode_clearImpersonatedJwt_forcesANewTokenOnTheNextCall() {
        String first = jwtExpiringIn(Duration.ofHours(2));
        String second = jwtExpiringIn(Duration.ofHours(2));
        TbClient client = apiKeyClientMinting(first, second);

        assertThat(client.getImpersonatedJwt()).isEqualTo(first);
        client.clearImpersonatedJwt();
        assertThat(client.getImpersonatedJwt()).isEqualTo(second);

        verify(client, times(2)).getUserToken(any());
    }

    @Test
    void apiKeyMode_getImpersonatedJwt_reissuesJwtOnceWithinRefreshMargin() {
        String nearlyExpired = jwtExpiringIn(Duration.ofSeconds(30));
        String fresh = jwtExpiringIn(Duration.ofHours(2));
        TbClient client = apiKeyClientMinting(nearlyExpired, fresh);

        assertThat(client.getImpersonatedJwt()).isEqualTo(nearlyExpired);
        assertThat(client.getImpersonatedJwt()).isEqualTo(fresh);
        assertThat(client.getImpersonatedJwt()).isEqualTo(fresh);

        verify(client, times(2)).getUserToken(any());
    }

    @Test
    void apiKeyMode_requireUser_validatesViaGetUserWithoutMintingJwt() {
        TbClient client = apiKeyClientWithUser();

        client.requireUser();

        verify(client, never()).getUserToken(any());
    }

    @Test
    void apiKeyMode_requireUser_getUserReturnsEmpty_throws() {
        TbClient client = apiKeyClient();
        doReturn(Optional.empty()).when(client).getUser();

        assertThatIllegalStateException().isThrownBy(client::requireUser);
    }

    @Test
    void apiKeyMode_getUserReturnsEmpty_getImpersonatedJwtThrows() {
        TbClient client = apiKeyClient();
        doReturn(Optional.empty()).when(client).getUser();

        assertThatIllegalStateException().isThrownBy(client::getImpersonatedJwt);
    }

    @Test
    void apiKeyMode_getUserThrowsHttpError_getImpersonatedJwtPropagates() {
        TbClient client = apiKeyClient();
        HttpClientErrorException httpError = HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", null, null, null);
        doThrow(httpError).when(client).getUser();

        assertThatThrownBy(client::getImpersonatedJwt).isSameAs(httpError);
    }

    @Test
    void apiKeyMode_getUserTokenReturnsEmpty_getImpersonatedJwtThrows() {
        TbClient client = apiKeyClientWithUser();
        doReturn(Optional.empty()).when(client).getUserToken(any());

        assertThatIllegalStateException().isThrownBy(client::getImpersonatedJwt);
    }

    @Test
    void apiKeyMode_init_validatesKeyWithoutLoggingIn() {
        TbClient client = apiKeyClientWithUser();

        ReflectionTestUtils.invokeMethod(client, "init");

        verify(client).getUser();
        verify(client, never()).login(anyString(), anyString());
    }

    @Test
    void apiKeyMode_init_failsStartupWhenKeyIsRejected() {
        TbClient client = apiKeyClient();
        doReturn(Optional.empty()).when(client).getUser();

        assertThatIllegalStateException().isThrownBy(() -> ReflectionTestUtils.invokeMethod(client, "init"));
    }

    @Test
    void loginMode_init_logsInWithoutCheckingApiKey() {
        TbClient client = spy(newClient("", "tenant@thingsboard.org", "tenant"));
        doNothing().when(client).login("tenant@thingsboard.org", "tenant");
        doReturn("jwt-token").when(client).getToken();

        ReflectionTestUtils.invokeMethod(client, "init");

        verify(client).login("tenant@thingsboard.org", "tenant");
        verify(client, never()).getUser();
    }

    @Test
    void apiKeyMode_apiKeyAuthCmd_carriesTheKeyAndNoToken() {
        AuthCmd cmd = newClient("my-api-key").apiKeyAuthCmd();

        assertThat(cmd.getApiKey()).isEqualTo("my-api-key");
        assertThat(cmd.getToken()).isNull();
    }

    @Test
    void apiKeyPresent_winsOverUsernamePassword() {
        TbClient client = newClient("my-api-key", "tenant@thingsboard.org", "tenant");

        assertThat(client.getAuthMode()).isEqualTo(TbClient.AuthMode.API_KEY);
    }

    @Test
    void blankApiKey_usesLoginMode() {
        TbClient client = newClient("", "tenant@thingsboard.org", "tenant");

        assertThat(client.getAuthMode()).isEqualTo(TbClient.AuthMode.LOGIN);
    }

    @Test
    void loginMode_blankUsername_constructorThrows() {
        assertThatIllegalStateException().isThrownBy(() -> newClient("", "", "tenant"));
    }

    @Test
    void loginMode_blankPassword_constructorThrows() {
        assertThatIllegalStateException().isThrownBy(() -> newClient("", "tenant@thingsboard.org", ""));
    }

    @Test
    void apiKeyMode_getImpersonatedJwt_authenticatesWithApiKeyAndReturnsImpersonatedJwt() {
        TbClient client = newClient("my-api-key");
        MockRestServiceServer server = MockRestServiceServer.createServer(client.getRestTemplate());
        UUID userId = UUID.randomUUID();
        String jwt = jwtExpiringIn(Duration.ofHours(2));
        server.expect(requestTo("http://example.com/api/auth/user"))
                .andExpect(header("X-Authorization", "ApiKey my-api-key"))
                .andRespond(withSuccess("{\"id\":{\"entityType\":\"USER\",\"id\":\"" + userId + "\"}}", MediaType.APPLICATION_JSON));
        server.expect(requestTo("http://example.com/api/user/" + userId + "/token"))
                .andExpect(header("X-Authorization", "ApiKey my-api-key"))
                .andRespond(withSuccess("{\"token\":\"" + jwt + "\"}", MediaType.APPLICATION_JSON));

        String result = client.getImpersonatedJwt();

        assertThat(result).isEqualTo(jwt);
        server.verify();
    }

}
