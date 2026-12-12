package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.InsufficientAuthenticationException;

class MossAuthenticationEntryPointTest {

    private final MossAuthenticationEntryPoint entryPoint = new MossAuthenticationEntryPoint();
    private final InsufficientAuthenticationException failure =
            new InsufficientAuthenticationException("not logged in");

    @Test
    void redirectsBrowserPagesToTheLogin() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/portal");
        MockHttpServletResponse response = new MockHttpServletResponse();

        entryPoint.commence(request, response, failure);

        assertThat(response.getStatus()).isEqualTo(302);
        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/portal");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_LOGIN))
                .isEqualTo(Boolean.TRUE);
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.SILENT_ATTEMPTED))
                .isNull();
    }

    @Test
    void rootEntryTargetsTheWorkbench() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/");
        MockHttpServletResponse response = new MockHttpServletResponse();

        entryPoint.commence(request, response, failure);

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/oauth2/authorization/grandtheory");
        assertThat(request.getSession(false).getAttribute(MossSessionAttributes.LOGIN_TARGET))
                .isEqualTo("/");
    }

    @Test
    void answersTheWebManifestWithoutARedirect() throws Exception {
        // The browser fetches the manifest without credentials; redirecting it
        // would run the whole login flow on every workbench load.
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/manifest.webmanifest");
        MockHttpServletResponse response = new MockHttpServletResponse();

        entryPoint.commence(request, response, failure);

        assertThat(response.getStatus()).isEqualTo(401);
        assertThat(response.getRedirectedUrl()).isNull();
        assertThat(response.getContentType()).startsWith("application/json");
        assertThat(response.getContentAsString()).contains("unauthorized");
    }
}
