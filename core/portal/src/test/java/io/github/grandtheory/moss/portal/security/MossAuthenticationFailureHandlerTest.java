package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.time.Duration;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

class MossAuthenticationFailureHandlerTest {

    private final PortalAuditService audit = mock(PortalAuditService.class);
    private final MossAuthenticationFailureHandler handler =
            new MossAuthenticationFailureHandler(properties(), audit);

    @Test
    void loginRequiredFallsBackOnceWithoutAuditingADenial() throws Exception {
        MockHttpServletRequest request = requestWith(true, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request, response, error("login_required"));

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isNull();
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_ATTEMPTED))
                .isEqualTo(Boolean.TRUE);
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/");
        verify(audit, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    void consentRequiredAlsoFallsBackOnce() throws Exception {
        MockHttpServletRequest request = requestWith(true, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request, response, error("consent_required"));

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        verify(audit, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    void interactionRequiredAlsoFallsBackOnce() throws Exception {
        MockHttpServletRequest request = requestWith(true, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request, response, error("interaction_required"));

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        verify(audit, never()).record(any(), any(), any(), any(), any(), any());
    }

    @Test
    void anAttemptedFallbackDoesNotFallBackAgain() throws Exception {
        MockHttpServletRequest request = requestWith(false, true);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request, response, error("login_required"));

        assertThat(response.getRedirectedUrl()).isEqualTo("/error?code=login_required");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_ATTEMPTED))
                .isNull();
        verify(audit).record("t_default", null, "grandtheory", null,
                PortalEventType.LOGIN_DENIED, "login_required");
    }

    @Test
    void accessDeniedGoesTo403AndIsAudited() throws Exception {
        MockHttpServletRequest request = requestWith(true, null);
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request, response, error("access_denied"));

        assertThat(response.getRedirectedUrl()).isEqualTo("/403");
        verify(audit).record("t_default", null, "grandtheory", null,
                PortalEventType.LOGIN_DENIED, "access_denied");
    }

    @Test
    void serverErrorGoesToTheErrorPageAndClearsRoutingState() throws Exception {
        MockHttpServletRequest request = requestWith(false, null);
        request.getSession(true).setAttribute(
                MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN, "s_project_42");
        MockHttpServletResponse response = new MockHttpServletResponse();

        handler.onAuthenticationFailure(request, response, error("server_error"));

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/error?code=server_error&moss_open_session=s_project_42");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isNull();
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isNull();
        assertThat(request.getSession(false).getAttribute(
                        MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN))
                .isNull();
    }

    private static MockHttpServletRequest requestWith(boolean silent, Boolean attempted) {
        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", "/login/oauth2/code/grandtheory");
        request.getSession(true).setAttribute(
                MossSessionAttributes.LOGIN_TARGET, "/");
        request.getSession(true).setAttribute(MossSessionAttributes.SILENT_LOGIN, silent);
        if (attempted != null) {
            request.getSession(true).setAttribute(
                    MossSessionAttributes.SILENT_ATTEMPTED, attempted);
        }
        return request;
    }

    private static OAuth2AuthenticationException error(String code) {
        return new OAuth2AuthenticationException(new OAuth2Error(code, "test", null));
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
