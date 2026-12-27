package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.registration.InMemoryClientRegistrationRepository;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.ClientAuthenticationMethod;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUserAuthority;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.HostState;
import io.github.grandtheory.moss.portal.host.HostStatus;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

@SpringBootTest(properties = {
        "moss.portal.allowed-sub=prn_test",
        "moss.portal.base-url=http://localhost:8080",
        "moss.portal.storage.file-isolation=off",
        "moss.portal.storage.root=${java.io.tmpdir}/moss-portal-notify-test",
        "moss.portal.android.package-name=cn.grandtheory.moss",
        "moss.portal.android.sha256-fingerprints=AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:"
                + "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99",
        "moss.portal.tool-guard.enabled=false"
})
@AutoConfigureMockMvc
@Import(NotificationApiTest.FakeClient.class)
class NotificationApiTest {

    private static final String ORIGIN = "http://localhost:8080";
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MossAssembly assembly;

    @Autowired
    private PortalNotificationDelivery delivery;

    @MockitoBean
    private HostManager hosts;

    @BeforeEach
    void hostDefaults() {
        when(hosts.status(anyString())).thenReturn(HostStatus.of(HostState.NEW));
    }

    private MossOidcUser user(String sub) {
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "grandtheory", sub, "用户" + sub);
        OidcIdToken idToken = new OidcIdToken(
                "id-token", Instant.now(), Instant.now().plusSeconds(600),
                Map.of("sub", sub));
        OidcUser delegate = new DefaultOidcUser(
                List.of(new OidcUserAuthority(idToken)), idToken);
        Jwt access = Jwt.withTokenValue("access-token")
                .header("alg", "none")
                .claim("sub", sub)
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(600))
                .build();
        return new MossOidcUser(delegate, identity, access, "用户" + sub);
    }

    private static OAuth2AuthenticationToken auth(MossOidcUser user) {
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), "grandtheory");
    }

    private String uniqueSub() {
        return "prn_notify_" + UUID.randomUUID().toString().replace("-", "");
    }

    private String startPairing(MossOidcUser user) throws Exception {
        MvcResult result = mockMvc.perform(post("/portal/notifications/api/pairings")
                        .with(authentication(auth(user)))
                        .header("Origin", ORIGIN)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").isNotEmpty())
                .andExpect(jsonPath("$.pairingId").value(Matchers.startsWith("pr_")))
                .andReturn();
        return result.getResponse().getContentAsString();
    }

    private JsonNode pairDevice(String code, String deviceName) throws Exception {
        MvcResult result = mockMvc.perform(post("/portal/notifications/device/pair")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"deviceName\":\""
                                + deviceName + "\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.deviceId").value(Matchers.startsWith("dev_")))
                .andExpect(jsonPath("$.deviceToken").isNotEmpty())
                .andReturn();
        return JSON.readTree(result.getResponse().getContentAsString());
    }

    @Test
    void webApiRequiresLoginAndSameOriginAndStateExposesIntentActions() throws Exception {
        mockMvc.perform(get("/portal/notifications/api/state")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized());

        MossOidcUser user = user(uniqueSub());
        mockMvc.perform(post("/portal/notifications/api/pairings")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("E_ORIGIN_DENIED"));
        mockMvc.perform(post("/portal/notifications/api/pairings")
                        .with(authentication(auth(user)))
                        .header("Origin", "https://evil.example")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("E_ORIGIN_DENIED"));

        String state = mockMvc.perform(get("/portal/notifications/api/state")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.supported").value(true))
                .andExpect(jsonPath("$.localDevice").value(Matchers.nullValue()))
                .andExpect(jsonPath("$.devices").isArray())
                .andReturn().getResponse().getContentAsString();
        JsonNode node = JSON.readTree(state);
        assertThat(node.path("actions").path("requestPermission").asText())
                .isEqualTo("intent://notifications/permission#Intent;scheme=mossnotify;"
                        + "package=cn.grandtheory.moss;end");
        assertThat(node.path("actions").path("openSystemSettings").asText())
                .contains("intent://notifications/settings");
        assertThat(node.path("actions").path("resumeService").asText())
                .contains("intent://notifications/resume");

        String pairing = startPairing(user);
        JsonNode pairingNode = JSON.readTree(pairing);
        assertThat(pairingNode.path("intentUri").asText())
                .startsWith("intent://notifications/pair?code=")
                .endsWith("#Intent;scheme=mossnotify;package=cn.grandtheory.moss;end");
    }

    @Test
    void pairingExchangesOnceReturnsCookieAndSupportsDeniedRetry() throws Exception {
        MossOidcUser user = user(uniqueSub());
        String pairing = startPairing(user);
        JsonNode node = JSON.readTree(pairing);
        String pairingId = node.path("pairingId").asText();
        String code = node.path("code").asText();

        mockMvc.perform(get("/portal/notifications/api/pairings/" + pairingId)
                        .with(authentication(auth(user)))
                        .header("X-Moss-Pairing-Code", code)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PENDING"));

        JsonNode paired = pairDevice(code, "OPPO Find X8");
        String deviceId = paired.path("deviceId").asText();
        String token = paired.path("deviceToken").asText();
        assertThat(token).isNotEqualTo(code);

        mockMvc.perform(get("/portal/notifications/api/pairings/" + pairingId)
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("E_FORBIDDEN"));
        MvcResult pairedResult = mockMvc.perform(
                        get("/portal/notifications/api/pairings/" + pairingId)
                                .with(authentication(auth(user)))
                                .header("X-Moss-Pairing-Code", code)
                                .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("PAIRED"))
                .andExpect(jsonPath("$.deviceId").value(deviceId))
                .andExpect(jsonPath("$.device.name").value("OPPO Find X8"))
                .andReturn();
        String setCookie = pairedResult.getResponse().getHeader("Set-Cookie");
        assertThat(setCookie)
                .contains("MOSS_NOTIFY_DEVICE=" + deviceId)
                .contains("HttpOnly")
                .contains("SameSite=Lax")
                .contains("Path=/");

        mockMvc.perform(post("/portal/notifications/device/pair")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + code + "\",\"deviceName\":\"第二台\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("E_PAIRING_NOT_PENDING"));
        mockMvc.perform(post("/portal/notifications/device/pair")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"not-a-real-code\",\"deviceName\":\"第二台\"}"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("E_PAIRING_NOT_FOUND"));

        String state = mockMvc.perform(get("/portal/notifications/api/state")
                        .with(authentication(auth(user)))
                        .cookie(new jakarta.servlet.http.Cookie(
                                "MOSS_NOTIFY_DEVICE", deviceId))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.localDevice.deviceId").value(deviceId))
                .andExpect(jsonPath("$.latestPairing").doesNotExist())
                .andReturn().getResponse().getContentAsString();
        assertThat(JSON.readTree(state).path("devices")).hasSize(1);
        mockMvc.perform(get("/portal/notifications/api/devices")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.devices[0].deviceId").value(deviceId));

        String deniedPairing = startPairing(user);
        JsonNode deniedNode = JSON.readTree(deniedPairing);
        String deniedCode = deniedNode.path("code").asText();
        String deniedId = deniedNode.path("pairingId").asText();
        mockMvc.perform(post("/portal/notifications/device/pair-denied")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"code\":\"" + deniedCode
                                + "\",\"reason\":\"permission-denied\"}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.denied").value(true));
        mockMvc.perform(get("/portal/notifications/api/pairings/" + deniedId)
                        .with(authentication(auth(user)))
                        .header("X-Moss-Pairing-Code", deniedCode)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("DENIED"));
        JsonNode retried = pairDevice(deniedCode, "重试设备");
        assertThat(retried.path("deviceId").asText()).startsWith("dev_");
    }

    @Test
    void deviceApiRequiresBearerAndStatusAckAndUnbindAreScoped() throws Exception {
        MossOidcUser user = user(uniqueSub());
        JsonNode pairing = JSON.readTree(startPairing(user));
        JsonNode paired = pairDevice(pairing.path("code").asText(), "小米手机");
        String deviceId = paired.path("deviceId").asText();
        String token = paired.path("deviceToken").asText();

        mockMvc.perform(get("/portal/notifications/device/stream")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("E_DEVICE_UNAUTHORIZED"));
        mockMvc.perform(post("/portal/notifications/device/status")
                        .header("Authorization", "Bearer wrong-token")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notificationsEnabled\":true}"))
                .andExpect(status().isUnauthorized())
                .andExpect(jsonPath("$.error").value("E_DEVICE_UNAUTHORIZED"));
        mockMvc.perform(get("/portal/notifications/device/stream")
                        .header("Authorization", "Bearer " + token)
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("E_NOTIFICATIONS_DISABLED"));

        mockMvc.perform(post("/portal/notifications/device/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notificationsEnabled\":false}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.notificationsEnabled").value(false));
        mockMvc.perform(get("/portal/notifications/api/state")
                        .with(authentication(auth(user)))
                        .cookie(new jakarta.servlet.http.Cookie(
                                "MOSS_NOTIFY_DEVICE", deviceId))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.localDevice.status").value("PERMISSION_DENIED"));

        mockMvc.perform(post("/portal/notifications/device/ack")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventIds\":[]}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("E_BAD_ARGS"));
        mockMvc.perform(post("/portal/notifications/device/ack")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventIds\":[\"ntf_unknown\"]}"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.acked").value(1));

        MossOidcUser other = user(uniqueSub());
        mockMvc.perform(delete("/portal/notifications/api/devices/" + deviceId)
                        .with(authentication(auth(other)))
                        .header("Origin", ORIGIN)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error").value("E_DEVICE_NOT_FOUND"));
        mockMvc.perform(get("/portal/notifications/api/pairings/"
                        + pairing.path("pairingId").asText())
                        .with(authentication(auth(other)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("E_FORBIDDEN"));

        mockMvc.perform(delete("/portal/notifications/api/devices/" + deviceId)
                        .with(authentication(auth(user)))
                        .header("Origin", ORIGIN)
                        .cookie(new jakarta.servlet.http.Cookie(
                                "MOSS_NOTIFY_DEVICE", deviceId))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.unbound").value(true))
                .andExpect(header().stringValues("Set-Cookie",
                        hasItem(Matchers.allOf(
                                Matchers.containsString("MOSS_NOTIFY_DEVICE="),
                                Matchers.containsString("Max-Age=0")))));
        mockMvc.perform(post("/portal/notifications/device/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notificationsEnabled\":true}"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void testNotificationRequiresOnlineDeviceAndPresenceUpdatesForegroundState()
            throws Exception {
        MossOidcUser user = user(uniqueSub());
        JsonNode pairing = JSON.readTree(startPairing(user));
        JsonNode paired = pairDevice(pairing.path("code").asText(), "OPPO Find X8");
        String deviceId = paired.path("deviceId").asText();
        String token = paired.path("deviceToken").asText();

        mockMvc.perform(post("/portal/notifications/api/devices/" + deviceId + "/test")
                        .with(authentication(auth(user)))
                        .header("Origin", ORIGIN)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.error").value("E_DEVICE_OFFLINE"));

        mockMvc.perform(post("/portal/notifications/device/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notificationsEnabled\":true}"))
                .andExpect(status().isOk());
        MvcResult stream = mockMvc.perform(get("/portal/notifications/device/stream")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Moss-Notifications-Enabled", "1")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        MockHttpServletResponse streamResponse = stream.getResponse();
        assertThat(streamResponse.getContentType()).startsWith("text/event-stream");
        assertThat(streamResponse.getHeader("Cache-Control")).isEqualTo("no-cache");
        assertThat(streamResponse.getHeader("X-Accel-Buffering")).isEqualTo("no");

        mockMvc.perform(post("/portal/notifications/api/devices/" + deviceId + "/test")
                        .with(authentication(auth(user)))
                        .header("Origin", ORIGIN)
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isAccepted())
                .andExpect(jsonPath("$.accepted").value(true));
        assertThat(streamResponse.getContentAsString())
                .contains("event:notification")
                .contains("测试通知")
                .contains("Moss 完成通知已开启");

        mockMvc.perform(post("/portal/notifications/api/presence")
                        .with(authentication(auth(user)))
                        .header("Origin", ORIGIN)
                        .cookie(new jakarta.servlet.http.Cookie(
                                "MOSS_NOTIFY_DEVICE", deviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visible\":true}"))
                .andExpect(status().isNoContent());
        assertThat(delivery.isWebForeground(deviceId)).isTrue();
        mockMvc.perform(post("/portal/notifications/api/presence")
                        .with(authentication(auth(user)))
                        .header("Origin", ORIGIN)
                        .cookie(new jakarta.servlet.http.Cookie(
                                "MOSS_NOTIFY_DEVICE", deviceId))
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"visible\":false}"))
                .andExpect(status().isNoContent());
        assertThat(delivery.isWebForeground(deviceId)).isFalse();
        delivery.close(deviceId);
    }

    @Test
    void pendingNotificationsReplayOnStreamAndAckClearsThem() throws Exception {
        MossOidcUser user = user(uniqueSub());
        JsonNode pairing = JSON.readTree(startPairing(user));
        JsonNode paired = pairDevice(pairing.path("code").asText(), "华为手机");
        String deviceId = paired.path("deviceId").asText();
        String token = paired.path("deviceToken").asText();
        PrincipalContext identity = user.identity();
        Session session = new Session(
                "s_main_notify_replay", new SessionScope(
                        identity.tenant().tenantId(),
                        identity.principal().principalId(),
                        identity.workspace().workspaceId(),
                        identity.agent().agentId()),
                SessionStatus.ACTIVE, Instant.now(), SessionRole.MAIN, null, null, null);
        assertThat(assembly.notificationService().recordCompletion(
                identity.principal(), session, null, "离线完成的结论",
                "evt_notify_replay_" + UUID.randomUUID())).isTrue();

        MvcResult stream = mockMvc.perform(get("/portal/notifications/device/stream")
                        .header("Authorization", "Bearer " + token)
                        .header("X-Moss-Notifications-Enabled", "1")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        MockHttpServletResponse response = stream.getResponse();
        assertThat(response.getContentAsString())
                .contains(":connected")
                .contains("event:notification")
                .contains("主会话已完成")
                .contains("离线完成的结论");
        // SENT 未 ACK 仍会在重连时补发；通过 ACK 后不能再补发。
        String content = response.getContentAsString();
        int idStart = content.indexOf("\"eventId\":\"") + "\"eventId\":\"".length();
        String eventId = content.substring(idStart, content.indexOf('"', idStart));
        mockMvc.perform(post("/portal/notifications/device/ack")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"eventIds\":[\"" + eventId + "\"]}"))
                .andExpect(status().isOk());
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).isEmpty();
        delivery.close(deviceId);
    }

    @Test
    void openRoutePreservesSessionThroughLoginAndLogoutUnbindsDevice() throws Exception {
        mockMvc.perform(get("/portal/open").param("session", "bad/session"))
                .andExpect(status().isBadRequest());

        MvcResult rootLogin = mockMvc.perform(get("/")
                        .param("moss_open_session", "s_starting_42"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/oauth2/authorization/grandtheory"))
                .andReturn();
        assertThat(rootLogin.getRequest().getSession(false)
                .getAttribute("moss.openSessionAfterLogin")).isEqualTo("s_starting_42");

        MvcResult unauthenticated = mockMvc.perform(
                        get("/portal/open").param("session", "s_project_42"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/oauth2/authorization/grandtheory"))
                .andReturn();
        assertThat(unauthenticated.getRequest().getSession(false)
                .getAttribute("moss.openSessionAfterLogin")).isEqualTo("s_project_42");

        MossOidcUser user = user(uniqueSub());
        mockMvc.perform(get("/portal/open").param("session", "s_project_42")
                        .with(authentication(auth(user))))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/?moss_open_session=s_project_42"));

        JsonNode pairing = JSON.readTree(startPairing(user));
        JsonNode paired = pairDevice(pairing.path("code").asText(), "退出测试手机");
        String deviceId = paired.path("deviceId").asText();
        String token = paired.path("deviceToken").asText();
        mockMvc.perform(post("/logout")
                        .with(authentication(auth(user)))
                        .with(csrf())
                        .cookie(new jakarta.servlet.http.Cookie(
                                "MOSS_NOTIFY_DEVICE", deviceId)))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/logged-out"))
                .andExpect(header().stringValues("Set-Cookie",
                        hasItem(Matchers.allOf(
                                Matchers.containsString("MOSS_NOTIFY_DEVICE="),
                                Matchers.containsString("Max-Age=0")))));
        mockMvc.perform(post("/portal/notifications/device/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"notificationsEnabled\":true}"))
                .andExpect(status().isUnauthorized());
    }

    @TestConfiguration
    static class FakeClient {
        @Bean
        ClientRegistrationRepository clientRegistrationRepository() {
            ClientRegistration registration = ClientRegistration.withRegistrationId("grandtheory")
                    .clientId("moss-web")
                    .clientSecret("test")
                    .clientAuthenticationMethod(ClientAuthenticationMethod.CLIENT_SECRET_BASIC)
                    .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                    .redirectUri("{baseUrl}/login/oauth2/code/grandtheory")
                    .scope("openid", "profile")
                    .authorizationUri("https://auth.example.com/oauth2/authorize")
                    .tokenUri("https://auth.example.com/oauth2/token")
                    .jwkSetUri("https://auth.example.com/oauth2/jwks")
                    .userInfoUri("https://auth.example.com/userinfo")
                    .issuerUri("https://auth.example.com")
                    .userNameAttributeName("sub")
                    .clientName("Grand Theory")
                    .build();
            return new InMemoryClientRegistrationRepository(registration);
        }
    }
}
