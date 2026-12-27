package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

class MossLoginRedirectsTest {

    @Test
    void marksAWorkbenchEntryAsSilentAndTargetsRoot() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        MockHttpServletResponse response = new MockHttpServletResponse();

        MossLoginRedirects.beginLogin(request, response);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isEqualTo(Boolean.TRUE);
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_ATTEMPTED))
                .isNull();
    }

    @Test
    void keepsAnExplicitPortalEntryAsTheTarget() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/portal");
        MockHttpServletResponse response = new MockHttpServletResponse();

        MossLoginRedirects.beginLogin(request, response);

        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/portal");
    }

    @Test
    void normalizesEverythingElseToRoot() {
        assertThat(MossLoginRedirects.target(
                new MockHttpServletRequest("GET", "/portal/starting"))).isEqualTo("/");
        assertThat(MossLoginRedirects.target(
                new MockHttpServletRequest("GET", "/portal/unknown"))).isEqualTo("/");
        assertThat(MossLoginRedirects.target(
                new MockHttpServletRequest("GET", "/workbench/api/echo"))).isEqualTo("/");
        assertThat(MossLoginRedirects.target(
                new MockHttpServletRequest("GET", "/portal/"))).isEqualTo("/portal");
    }

    @Test
    void clearsAPreviousSilentAttemptWhenStartingANewLogin() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        request.getSession(true).setAttribute(
                MossSessionAttributes.SILENT_ATTEMPTED, Boolean.TRUE);

        MossLoginRedirects.beginLogin(request, new MockHttpServletResponse());

        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_ATTEMPTED))
                .isNull();
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isEqualTo(Boolean.TRUE);
    }
}
