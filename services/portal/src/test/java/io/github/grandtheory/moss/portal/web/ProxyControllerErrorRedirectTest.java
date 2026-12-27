package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

class ProxyControllerErrorRedirectTest {

    @Test
    void pageProxyFailureRedirectPreservesValidatedOpenSession() throws Exception {
        ProxyService proxy = mock(ProxyService.class);
        doThrow(new IllegalStateException("upstream down"))
                .when(proxy).forward(any(), any(), any());
        MossPortalProperties properties = new MossPortalProperties(
                "t_default", "Default", null, "moss", "moss",
                "http://localhost:8080", java.time.Duration.ofDays(7),
                null, null, null, null, null, null,
                null
            );
        ProxyController controller = new ProxyController(proxy, properties);
        PrincipalContext identity = mock(PrincipalContext.class);
        Principal principal = mock(Principal.class);
        when(principal.principalId()).thenReturn("p_test");
        when(identity.principal()).thenReturn(principal);
        MossOidcUser user = mock(MossOidcUser.class);
        when(user.identity()).thenReturn(identity);
        MockHttpServletRequest request =
                new MockHttpServletRequest("GET", "/workbench/");
        request.addHeader("Accept", "text/html");
        request.setParameter("moss_open_session", "s_project_42");
        MockHttpServletResponse response = new MockHttpServletResponse();

        controller.proxy(request, response, user);

        assertThat(response.getRedirectedUrl())
                .isEqualTo("/error?from=proxy&moss_open_session=s_project_42");
    }
}
