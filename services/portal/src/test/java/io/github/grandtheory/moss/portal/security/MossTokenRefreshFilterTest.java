package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidationException;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;

/** T4：快过期的 access token 静默续期；失败清会话回登录入口。 */
class MossTokenRefreshFilterTest {

    private final OAuth2AuthorizedClientManager manager =
            mock(OAuth2AuthorizedClientManager.class);
    private final MossAccessTokenValidator validator = mock(MossAccessTokenValidator.class);
    private final MossTokenRefreshFilter filter = new MossTokenRefreshFilter(manager, validator);

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void passesThroughWithoutAuthentication() throws Exception {
        AtomicBoolean chained = new AtomicBoolean();

        filter.doFilter(new MockHttpServletRequest("GET", "/workbench"),
                new MockHttpServletResponse(), (request, response) -> chained.set(true));

        assertThat(chained).isTrue();
    }

    @Test
    void doesNotRefreshAFreshToken() throws Exception {
        MossOidcUser user = user(Instant.now().plusSeconds(600));
        login(user);
        AtomicBoolean chained = new AtomicBoolean();

        filter.doFilter(new MockHttpServletRequest("GET", "/workbench"),
                new MockHttpServletResponse(), (request, response) -> chained.set(true));

        assertThat(chained).isTrue();
        assertThat(user.accessToken().getTokenValue()).isEqualTo("access-token");
    }

    @Test
    void refreshesATokenThatIsAboutToExpire() throws Exception {
        MossOidcUser user = user(Instant.now().plusSeconds(10));
        login(user);
        Jwt refreshed = Jwt.withTokenValue("fresh-token")
                .header("alg", "none")
                .claim("sub", "prn_test")
                .claim("name", "林知远")
                .issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(600))
                .build();
        when(manager.authorize(any())).thenReturn(client("fresh-token"));
        when(validator.validate("fresh-token")).thenReturn(refreshed);
        AtomicBoolean chained = new AtomicBoolean();

        filter.doFilter(new MockHttpServletRequest("GET", "/workbench"),
                new MockHttpServletResponse(), (request, response) -> chained.set(true));

        assertThat(chained).isTrue();
        assertThat(user.accessToken().getTokenValue()).isEqualTo("fresh-token");
    }

    @Test
    void sendsTo403WhenTheRefreshedTokenLosesTheRole() throws Exception {
        MossOidcUser user = user(Instant.now().plusSeconds(10));
        login(user);
        when(manager.authorize(any())).thenReturn(client("fresh-token"));
        when(validator.validate("fresh-token")).thenThrow(new JwtValidationException(
                "denied",
                List.of(new org.springframework.security.oauth2.core.OAuth2Error(
                        "access_denied", "缺少 moss 角色", null))));
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(new MockHttpServletRequest("GET", "/workbench"),
                response, (request, result) -> {
                });

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl()).isEqualTo("/403");
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    @Test
    void endsTheSessionWhenRefreshFails() throws Exception {
        MossOidcUser user = user(Instant.now().plusSeconds(10));
        login(user);
        when(manager.authorize(any())).thenReturn(null);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/workbench");
        MockHttpServletResponse response = new MockHttpServletResponse();

        filter.doFilter(request, response, (req, result) -> {
        });

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isEqualTo(Boolean.TRUE);
        assertThat(SecurityContextHolder.getContext().getAuthentication()).isNull();
    }

    private static OAuth2AuthorizedClient client(String token) {
        return new OAuth2AuthorizedClient(
                ClientRegistration.withRegistrationId("grandtheory")
                        .clientId("moss-web")
                        .clientSecret("test")
                        .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                        .redirectUri("{baseUrl}/login/oauth2/code/grandtheory")
                        .authorizationUri("http://localhost:1/authorize")
                        .tokenUri("http://localhost:1/token")
                        .build(),
                "prn_test",
                new OAuth2AccessToken(
                        OAuth2AccessToken.TokenType.BEARER, token,
                        Instant.now(), Instant.now().plusSeconds(600)));
    }

    private static void login(MossOidcUser user) {
        SecurityContextHolder.getContext().setAuthentication(
                new OAuth2AuthenticationToken(user, user.getAuthorities(), "grandtheory"));
    }

    private static MossOidcUser user(Instant accessExpiry) {
        Instant now = Instant.now();
        DefaultOidcUser delegate = new DefaultOidcUser(
                List.of(),
                new OidcIdToken("id-token", now, now.plusSeconds(300),
                        Map.of("sub", "prn_test")));
        Jwt access = Jwt.withTokenValue("access-token")
                .header("alg", "none")
                .claim("sub", "prn_test")
                .issuedAt(now)
                .expiresAt(accessExpiry)
                .build();
        return new MossOidcUser(delegate, identity(), access, "林知远");
    }

    private static PrincipalContext identity() {
        Tenant tenant = new Tenant("t_default", "Default", TenantStatus.ACTIVE);
        Principal principal = new Principal(
                "p_test", "t_default", PrincipalKind.HUMAN, null,
                "林知远", 30001, PrincipalStatus.ACTIVE);
        Workspace workspace = new Workspace(
                "ws_p_test", "t_default", "p_test",
                Workspace.relativePathFor("t_default", "p_test"), WorkspaceStatus.ACTIVE);
        Agent agent = new Agent(
                "main@p_test", "t_default", "p_test", AgentKind.MAIN,
                "Moss", AgentStatus.ACTIVE);
        return new PrincipalContext(tenant, principal, workspace, agent);
    }
}
