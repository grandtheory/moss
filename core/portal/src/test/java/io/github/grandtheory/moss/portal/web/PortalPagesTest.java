package io.github.grandtheory.moss.portal.web;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.hamcrest.Matchers;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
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
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.util.UriComponentsBuilder;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.HostState;
import io.github.grandtheory.moss.portal.host.HostStatus;
import io.github.grandtheory.moss.portal.security.MossOidcUser;
import io.github.grandtheory.moss.portal.security.MossSessionAttributes;

@SpringBootTest(properties = {
        "moss.portal.allowed-sub=prn_test",
        "moss.portal.storage.file-isolation=off",
        "moss.portal.storage.root=${java.io.tmpdir}/moss-portal-test",
        "moss.portal.android.package-name=cn.grandtheory.moss",
        "moss.portal.android.sha256-fingerprints=AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99:"
                + "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99",
        "moss.portal.tool-guard.enabled=false"
})
@AutoConfigureMockMvc
@Import(PortalPagesTest.FakeClient.class)
class PortalPagesTest {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private MossAssembly assembly;

    @MockitoBean
    private HostManager hosts;

    @BeforeEach
    void hostStatusDefaultsToNew() {
        when(hosts.status(anyString())).thenReturn(HostStatus.of(HostState.NEW));
    }

    @Test
    void rootRedirectsToGrandTheoryWithASilentWorkbenchTarget() throws Exception {
        MvcResult result = mockMvc.perform(get("/"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/oauth2/authorization/grandtheory"))
                .andReturn();
        MockHttpSession session =
                (MockHttpSession) result.getRequest().getSession(false);
        org.assertj.core.api.Assertions.assertThat(
                        session.getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/");
        org.assertj.core.api.Assertions.assertThat(
                        session.getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isEqualTo(Boolean.TRUE);
    }

    @Test
    void publicErrorPagesRender() throws Exception {
        mockMvc.perform(get("/403"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("没有 Moss 访问权限")));
        mockMvc.perform(get("/logged-out"))
                .andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("已退出 Moss")));
    }

    @Test
    void startingPageDeclaresEachScriptConstantOnce() throws Exception {
        String html = mockMvc.perform(get("/portal/starting")
                        .with(authentication(auth(user()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        List<String> constants = declaredConstants(html);
        org.assertj.core.api.Assertions.assertThat(constants)
                .doesNotHaveDuplicates()
                .contains("statusUrl", "workbenchUrl", "entryUrl", "errorUrl",
                        "hostErrorUrl", "slow", "timer");
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("location.replace(workbenchUrl + location.search)")
                .contains("const workbenchUrl = \"\\/\";")
                .contains("const entryUrl = \"\\/portal\";");
    }

    private static List<String> declaredConstants(String html) {
        List<String> names = new java.util.ArrayList<>();
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\\bconst\\s+([A-Za-z_$][A-Za-z0-9_$]*)")
                .matcher(html);
        while (matcher.find()) {
            names.add(matcher.group(1));
        }
        return names;
    }

    @Test
    void reloginLinksGoThroughTheProtectedPortalEntry() throws Exception {
        for (String path : List.of("/403", "/logged-out", "/error?code=server_error")) {
            String html = mockMvc.perform(get(path))
                    .andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            org.assertj.core.api.Assertions.assertThat(html)
                    .contains("href=\"/portal\"")
                    .doesNotContain("href=\"/oauth2/authorization/grandtheory\"");
        }
    }

    @Test
    void entryRendersProductCopyAndNoTechnicalIds() throws Exception {
        MossOidcUser user = user();
        String html = mockMvc.perform(get("/portal").with(authentication(auth(user))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("<title>Moss 控制页</title>")
                .contains("你好，林知远")
                .contains("个人工作区")
                .contains("公司账号")
                .contains("pill state-new")
                .contains("name=\"_csrf\"")
                .doesNotContain("Principal")
                .doesNotContain("Workspace")
                .doesNotContain("Agent")
                .doesNotContain("Grand Theory")
                .doesNotContain("prn_");
    }

    @Test
    void errorPageOffersAHostRetryWithoutLosingTheSession() throws Exception {
        String html = mockMvc.perform(get("/error?from=host")
                        .with(authentication(auth(user()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("工作台没有启动")
                .contains("重试进入")
                .contains("name=\"_csrf\"");
    }

    @Test
    void proxyErrorPageOffersReturnToWorkbench() throws Exception {
        String html = mockMvc.perform(get("/error?from=proxy")
                        .with(authentication(auth(user()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("工作台暂时不可用")
                .contains("返回工作台");
    }

    @Test
    void proxyErrorPagePreservesOpenSessionTarget() throws Exception {
        String html = mockMvc.perform(get("/error?from=proxy")
                        .param("moss_open_session", "s_project_42")
                        .with(authentication(auth(user()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("返回工作台")
                .contains("/?moss_open_session=s_project_42");
    }

    @Test
    void serverErrorsDoNotMasqueradeAsLoginFailures() throws Exception {
        String html = mockMvc.perform(get("/error")
                        .requestAttr("jakarta.servlet.error.status_code", 500))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("服务暂时不可用")
                .doesNotContain("登录没有完成");
    }

    @Test
    void missingPagesDoNotMasqueradeAsLoginFailures() throws Exception {
        String html = mockMvc.perform(get("/error")
                        .requestAttr("jakarta.servlet.error.status_code", 404))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("页面没有找到")
                .contains("返回控制页")
                .doesNotContain("登录没有完成");
    }

    @Test
    void forbiddenPageHasNoDeadLink() throws Exception {
        String html = mockMvc.perform(get("/403"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .doesNotContain("href=\"#\"")
                .doesNotContain("换账号")
                .contains("重新登录");
    }

    @Test
    void crossOriginProxyPostIsRejected() throws Exception {
        mockMvc.perform(post("/workbench/api/echo")
                        .with(authentication(auth(user())))
                        .header("Origin", "https://evil.example"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.error").value("origin_denied"));
    }

    @Test
    void logoutClearsTheSessionAndLandsOnTheLoggedOutPage() throws Exception {
        mockMvc.perform(post("/logout")
                        .with(authentication(auth(user())))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/logged-out"));
    }

    @Test
    void hostStatusStartsAsNew() throws Exception {
        mockMvc.perform(get("/portal/host-status")
                        .with(authentication(auth(user()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.state").value("NEW"));
    }

    @Test
    void rootRequiresAuthentication() throws Exception {
        mockMvc.perform(get("/"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/oauth2/authorization/grandtheory"));
    }

    @Test
    void rootStartsTheHostAndWaitsOnTheStartingPage() throws Exception {
        when(hosts.ensureStarted(any(), any()))
                .thenReturn(HostStatus.of(HostState.STARTING));

        mockMvc.perform(get("/").with(authentication(auth(user()))))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/portal/starting"));
    }

    @Test
    void rootAndEnterPreserveOpenSessionQuery() throws Exception {
        when(hosts.ensureStarted(any(), any()))
                .thenReturn(HostStatus.of(HostState.STARTING));

        mockMvc.perform(get("/")
                        .param("moss_open_session", "s_project_42")
                        .with(authentication(auth(user()))))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/portal/starting?moss_open_session=s_project_42"));

        mockMvc.perform(post("/portal/enter")
                        .param("moss_open_session", "s_project_42")
                        .with(authentication(auth(user())))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl(
                        "/portal/starting?moss_open_session=s_project_42"));
    }

    @Test
    void portalEntryCarriesOpenSessionInHiddenInputAndLink() throws Exception {
        String html = mockMvc.perform(get("/portal")
                        .param("moss_open_session", "s_project_42")
                        .with(authentication(auth(user()))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("name=\"moss_open_session\"")
                .contains("value=\"s_project_42\"");
    }

    @Test
    void legacyAppEntryRedirectsToTheControlPage() throws Exception {
        mockMvc.perform(get("/app"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/portal"));
    }

    @Test
    void legacyAppPathsRedirectToTheRootPath() throws Exception {
        mockMvc.perform(get("/app/assets/app.js"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/assets/app.js"));
    }

    @Test
    void controlPageTrailingSlashAndUnknownChildrenReturnToTheControlPage() throws Exception {
        mockMvc.perform(get("/portal/").with(authentication(auth(user()))))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/portal"));
        mockMvc.perform(get("/portal/unknown").with(authentication(auth(user()))))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/portal"));
    }

    @Test
    void legacyAppRedirectKeepsTheQueryString() throws Exception {
        mockMvc.perform(get("/app/assets/app.js?v=2026"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/assets/app.js?v=2026"));
    }

    @Test
    void legacyWebSocketPathExplainsTheNewEndpoint() throws Exception {
        mockMvc.perform(get("/app/api/remote.mux")
                        .header("Upgrade", "websocket")
                        .with(authentication(auth(user()))))
                .andExpect(status().isBadRequest())
                .andExpect(content().string(Matchers.containsString("/api/remote.mux")));
    }

    @Test
    void portalCssIsServedExplicitlyAtTheRoot() throws Exception {
        mockMvc.perform(get("/portal.css"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/css"));
    }

    @Test
    void manifestIsServedPubliclyAtTheRoot() throws Exception {
        mockMvc.perform(get("/manifest.webmanifest"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/manifest+json"))
                .andExpect(content().string(Matchers.containsString("\"name\"")));
    }

    @Test
    void assetLinksIsServedPublicly() throws Exception {
        mockMvc.perform(get("/.well-known/assetlinks.json"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(header().string("Cache-Control",
                        Matchers.containsString("max-age=300")))
                .andExpect(content().string(Matchers.containsString(
                        "\"package_name\":\"cn.grandtheory.moss\"")))
                .andExpect(content().string(Matchers.containsString(
                        "AA:BB:CC:DD:EE:FF:00:11:22:33:44:55:66:77:88:99")));
    }

    @Test
    void assetLinksKeepsContentWithAQueryString() throws Exception {
        mockMvc.perform(get("/.well-known/assetlinks.json").param("v", "1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].target.namespace").value("android_app"))
                .andExpect(jsonPath("$[0].target.package_name").value("cn.grandtheory.moss"));
    }

    @Test
    void assetLinksSubpathsAreNotForwardedOrServed() throws Exception {
        mockMvc.perform(get("/.well-known/assetlinks.json/extra")
                        .with(authentication(auth(user()))))
                .andExpect(status().isNotFound());
    }

    @Test
    void pwaIconsAreServedPublicly() throws Exception {
        mockMvc.perform(get("/icons/icon-192.png"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("image/png"));
        mockMvc.perform(get("/icons/icon-512.png"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("image/png"));
        mockMvc.perform(get("/icons/icon-512-staging.png"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("image/png"));
        mockMvc.perform(get("/icons/apple-touch-icon.png"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("image/png"));
        mockMvc.perform(get("/icons/moss-icon.svg"))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("image/svg+xml"));
    }

    @Test
    void unknownPwaIconIsNotFound() throws Exception {
        mockMvc.perform(get("/icons/does-not-exist.png"))
                .andExpect(status().isNotFound());
    }

    @Test
    void encodedTraversalUnderIconsIsNotServed() throws Exception {
        mockMvc.perform(get("/icons/%2e%2e/portal.css"))
                .andExpect(status().is4xxClientError());
    }

    @Test
    void legacyWorkbenchAliasRedirectsToTheRoot() throws Exception {
        mockMvc.perform(get("/workbench").with(authentication(auth(user()))))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
    }

    @Test
    void apiRequestsGetA401JsonInsteadOfARedirect() throws Exception {
        mockMvc.perform(get("/api/echo"))
                .andExpect(status().isUnauthorized())
                .andExpect(content().contentTypeCompatibleWith("application/json"))
                .andExpect(jsonPath("$.error").value("unauthorized"));
    }

    @Test
    void authorizationRequestUsesPkce() throws Exception {
        mockMvc.perform(get("/oauth2/authorization/grandtheory"))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", Matchers.allOf(
                        Matchers.containsString("client_id=moss-web"),
                        Matchers.containsString("response_type=code"),
                        Matchers.containsString("code_challenge="),
                        Matchers.containsString("code_challenge_method=S256"),
                        Matchers.containsString("redirect_uri="))))
                .andExpect(header().string("Location",
                        Matchers.not(Matchers.containsString("prompt=none"))));
    }

    @Test
    void silentLoginAddsPromptNoneToTheAuthorizationRequest() throws Exception {
        mockMvc.perform(get("/oauth2/authorization/grandtheory")
                        .sessionAttr(MossSessionAttributes.SILENT_LOGIN, true))
                .andExpect(status().is3xxRedirection())
                .andExpect(header().string("Location", Matchers.allOf(
                        Matchers.containsString("prompt=none"),
                        Matchers.containsString("code_challenge="),
                        Matchers.containsString("code_challenge_method=S256"))));
    }

    @Test
    void loginRequiredFromTheRealCallbackFallsBackOnce() throws Exception {
        MvcResult authorization = mockMvc.perform(
                        get("/oauth2/authorization/grandtheory")
                                .sessionAttr(MossSessionAttributes.SILENT_LOGIN, true))
                .andExpect(status().is3xxRedirection())
                .andReturn();
        String location = authorization.getResponse().getRedirectedUrl();
        String state = java.net.URLDecoder.decode(
                UriComponentsBuilder.fromUriString(location)
                        .build().getQueryParams().getFirst("state"),
                java.nio.charset.StandardCharsets.UTF_8);
        MockHttpSession session =
                (MockHttpSession) authorization.getRequest().getSession(false);

        mockMvc.perform(get("/login/oauth2/code/grandtheory")
                        .param("error", "login_required")
                        .param("state", state)
                        .session(session))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/oauth2/authorization/grandtheory"));

        org.assertj.core.api.Assertions.assertThat(
                        session.getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isNull();
        org.assertj.core.api.Assertions.assertThat(
                        session.getAttribute(MossSessionAttributes.SILENT_ATTEMPTED))
                .isEqualTo(Boolean.TRUE);
    }

    @Test
    void enterStartsAHostAndWaitsOnTheStartingPage() throws Exception {
        when(hosts.ensureStarted(any(), any()))
                .thenReturn(HostStatus.of(HostState.STARTING));

        mockMvc.perform(post("/portal/enter")
                        .with(authentication(auth(user())))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/portal/starting"));
    }

    @Test
    void enterGoesStraightToTheWorkbenchWhenAlreadyReady() throws Exception {
        when(hosts.ensureStarted(any(), any()))
                .thenReturn(HostStatus.of(HostState.READY));

        mockMvc.perform(post("/portal/enter")
                        .with(authentication(auth(user())))
                        .with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/"));
    }

    @Test
    void entryFallsBackWhenTheNameIsMissing() throws Exception {
        String html = mockMvc.perform(get("/portal").with(authentication(auth(user(null)))))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        org.assertj.core.api.Assertions.assertThat(html)
                .contains("你好")
                .contains("当前账号")
                .doesNotContain("prn_");
    }

    private MossOidcUser user() {
        return user("林知远");
    }

    private MossOidcUser user(String name) {
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "grandtheory", "prn_test", "林知远");
        OidcIdToken idToken = new OidcIdToken(
                "id-token", Instant.now(), Instant.now().plusSeconds(600),
                Map.of("sub", "prn_test"));
        OidcUser delegate = new DefaultOidcUser(
                List.of(new OidcUserAuthority(idToken)), idToken);
        Jwt access = Jwt.withTokenValue("access-token")
                .header("alg", "none")
                .claim("sub", "prn_test")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(600))
                .build();
        return new MossOidcUser(delegate, identity, access, name);
    }

    private static org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken auth(
            MossOidcUser user) {
        return new org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken(
                user, user.getAuthorities(), "grandtheory");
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
                    .authorizationUri("http://localhost:1/oauth2/authorize")
                    .tokenUri("http://localhost:1/oauth2/token")
                    .jwkSetUri("http://localhost:1/oauth2/jwks")
                    .userInfoUri("http://localhost:1/userinfo")
                    .userNameAttributeName("sub")
                    .issuerUri("http://localhost:1")
                    .build();
            return new InMemoryClientRegistrationRepository(registration);
        }
    }
}
