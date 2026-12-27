package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.client.authentication.OAuth2AuthenticationToken;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.jwt.Jwt;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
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
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

class MossAuthenticationSuccessHandlerTest {

    private final PortalAuditService audit = mock(PortalAuditService.class);
    private final MossAuthenticationSuccessHandler handler =
            new MossAuthenticationSuccessHandler(properties(), audit);

    @Test
    void silentLoginTargetsTheWorkbenchAndClearsRoutingAttributes() throws Exception {
        MockHttpServletRequest request = requestWith("/", true, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, authentication());

        assertThat(response.getRedirectedUrl()).isEqualTo("/");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isNull();
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isNull();
        verify(audit).record("t_default", "p_test", "grandtheory", "prn_test",
                PortalEventType.LOGIN_SUCCEEDED, "silent");
    }

    @Test
    void silentLoginToExplicitPortalStaysOnPortal() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(
                requestWith("/portal", true, null), response, authentication());

        assertThat(response.getRedirectedUrl()).isEqualTo("/portal");
    }

    @Test
    void manualFallbackTargetsPortal() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(
                requestWith("/", false, true), response, authentication());

        assertThat(response.getRedirectedUrl()).isEqualTo("/portal");
        verify(audit).record("t_default", "p_test", "grandtheory", "prn_test",
                PortalEventType.LOGIN_SUCCEEDED, "fallback");
    }

    @Test
    void manualFallbackToExplicitPortalStaysOnPortal() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(
                requestWith("/portal", false, true), response, authentication());

        assertThat(response.getRedirectedUrl()).isEqualTo("/portal");
        verify(audit).record("t_default", "p_test", "grandtheory", "prn_test",
                PortalEventType.LOGIN_SUCCEEDED, "fallback");
    }

    @Test
    void directLoginWithoutRoutingAttributesKeepsTheOldPortalLanding() throws Exception {
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(
                requestWith(null, false, null), response, authentication());

        assertThat(response.getRedirectedUrl()).isEqualTo("/portal");
        verify(audit).record("t_default", "p_test", "grandtheory", "prn_test",
                PortalEventType.LOGIN_SUCCEEDED, "manual");
    }

    @Test
    void openSessionAfterLoginTakesPriorityAndIsCleared() throws Exception {
        MockHttpServletRequest request = requestWith("/", true, null);
        request.getSession(false).setAttribute(
                MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN, "s_project_42");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, authentication());

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/?moss_open_session=s_project_42");
        assertThat(request.getSession(false)
                .getAttribute(MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN)).isNull();
    }

    @Test
    void invalidOpenSessionFallsBackToOrdinaryLanding() throws Exception {
        MockHttpServletRequest request = requestWith("/", true, null);
        request.getSession(false).setAttribute(
                MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN, "bad/session");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationSuccess(request, response, authentication());

        assertThat(response.getRedirectedUrl()).isEqualTo("/");
    }

    @Test
    void explicitPortalWinsOverSilentLanding() {
        assertThat(MossAuthenticationSuccessHandler.landing("/portal", true))
                .isEqualTo("/portal");
        assertThat(MossAuthenticationSuccessHandler.landing("/", true)).isEqualTo("/");
        assertThat(MossAuthenticationSuccessHandler.landing("/", false)).isEqualTo("/portal");
    }

    private static MockHttpServletRequest requestWith(
            String target, boolean silent, Boolean attempted) {
        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", "/login/oauth2/code/grandtheory");
        if (target != null) {
            request.getSession(true).setAttribute(MossSessionAttributes.LOGIN_TARGET, target);
        }
        request.getSession(true).setAttribute(MossSessionAttributes.SILENT_LOGIN, silent);
        if (attempted != null) {
            request.getSession(true).setAttribute(
                    MossSessionAttributes.SILENT_ATTEMPTED, attempted);
        }
        return request;
    }

    private static OAuth2AuthenticationToken authentication() {
        Instant now = Instant.now();
        DefaultOidcUser delegate = new DefaultOidcUser(
                List.of(),
                new OidcIdToken("id-token", now, now.plusSeconds(300),
                        Map.of("sub", "prn_test")));
        Jwt access = Jwt.withTokenValue("access-token")
                .header("alg", "none")
                .claim("sub", "prn_test")
                .issuedAt(now)
                .expiresAt(now.plusSeconds(600))
                .build();
        MossOidcUser user = new MossOidcUser(delegate, identity(), access, "林知远");
        return new OAuth2AuthenticationToken(user, user.getAuthorities(), "grandtheory");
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

    private static MossPortalProperties properties() {
        return new MossPortalProperties(
                "t_default", "Default", null, "moss", "moss",
                "http://localhost:8080", Duration.ofDays(7),
                null, null, null, null, null, null,
                null
            );
    }
}
