package io.github.grandtheory.moss.portal.localagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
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

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.HostState;
import io.github.grandtheory.moss.portal.host.HostStatus;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

@SpringBootTest(properties = {
        "moss.portal.allowed-sub=prn_test",
        "moss.portal.base-url=http://localhost:8080",
        "moss.portal.storage.file-isolation=off",
        "moss.portal.storage.root=${java.io.tmpdir}/moss-portal-local-agent-security",
        "moss.portal.tool-guard.enabled=false"
})
@AutoConfigureMockMvc
@Import(LocalAgentSecurityTest.FakeClient.class)
class LocalAgentSecurityTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MossAssembly assembly;

    @Autowired
    private LocalAgentProperties properties;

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

    @Test
    void unauthenticatedBffReturnsJson401NotRedirect() throws Exception {
        mockMvc.perform(get("/portal/local-agents/api/projects")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("{\"error\":\"unauthorized\"}"));
        mockMvc.perform(get("/portal/local-agents/api/agents/a1/streams/session:s1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(status().isUnauthorized())
                .andExpect(content().string("{\"error\":\"unauthorized\"}"));
    }

    @Test
    void disabledFeatureReturnsEmptyProjectsWithoutErrorAndNoStore() throws Exception {
        MossOidcUser user = user("prn_v47_disabled");
        mockMvc.perform(get("/portal/local-agents/api/projects")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isOk())
                .andExpect(header().string("Cache-Control", "no-store"))
                .andExpect(jsonPath("$.enabled").value(false))
                .andExpect(jsonPath("$.agents").isArray())
                .andExpect(jsonPath("$.projects").isArray());
        mockMvc.perform(get("/portal/local-agents/api/agents/a1")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.error.code").value("E_LOCAL_AGENT_DISABLED"));
        assertThat(properties.usable()).isFalse();
        assertThat(properties.toString()).doesNotContain("caller-secret");
    }

    @Test
    void nonGetRequiresCsrfAndUnknownApiPathIsJson404NotRedirect() throws Exception {
        MossOidcUser user = user("prn_v47_csrf");
        // 未带 CSRF 的 POST 被 Spring Security 拒绝（403）。
        mockMvc.perform(post("/portal/local-agents/api/projects")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
        // 带 CSRF 但跨源/无 Origin 被拒绝，不触达远端，也不会落到 /portal/** 的 302。
        mockMvc.perform(post("/portal/local-agents/api/projects")
                        .with(authentication(auth(user)))
                        .with(csrf())
                        .header("Origin", "https://evil.example")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("E_LOCAL_AGENT_FORBIDDEN"));
        mockMvc.perform(post("/portal/local-agents/api/projects")
                        .with(authentication(auth(user)))
                        .with(csrf())
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error.code").value("E_LOCAL_AGENT_FORBIDDEN"));
        // 同源 + CSRF 的非 GET 请求返回 JSON 405（PUT/PATCH/DELETE 同样）。
        for (org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request
                : List.of(post("/portal/local-agents/api/projects"),
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(
                                "/portal/local-agents/api/projects"),
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch(
                                "/portal/local-agents/api/projects"),
                        org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete(
                                "/portal/local-agents/api/projects"))) {
            mockMvc.perform(request
                            .with(authentication(auth(user)))
                            .with(csrf())
                            .header("Origin", "http://localhost:8080")
                            .accept(MediaType.APPLICATION_JSON))
                    .andExpect(status().isMethodNotAllowed())
                    .andExpect(header().string("Allow", "GET"))
                    .andExpect(jsonPath("$.error.code").value("E_LOCAL_AGENT_METHOD_NOT_ALLOWED"));
        }

        mockMvc.perform(get("/portal/local-agents/api/not-a-route")
                        .with(authentication(auth(user)))
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.error.code").value("E_LOCAL_AGENT_NOT_FOUND"));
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
