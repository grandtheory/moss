package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

class SilentAwareAuthorizationRequestResolverTest {

    private static final OAuth2AuthorizationRequest AUTHORIZATION_REQUEST =
            OAuth2AuthorizationRequest.authorizationCode()
                    .authorizationUri("http://gt.example/oauth2/authorize")
                    .clientId("moss-web")
                    .redirectUri("http://moss.example/login/oauth2/code/grandtheory")
                    .state("state")
                    .scopes(Set.of("openid"))
                    .build();

    private final SilentAwareAuthorizationRequestResolver resolver =
            new SilentAwareAuthorizationRequestResolver(delegate());

    @Test
    void addsPromptNoneOnlyForASilentLogin() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/oauth2/authorization/grandtheory");
        request.getSession(true).setAttribute(
                MossSessionAttributes.SILENT_LOGIN, Boolean.TRUE);

        OAuth2AuthorizationRequest resolved = resolver.resolve(request);

        assertThat(resolved.getAdditionalParameters())
                .containsEntry(SilentAwareAuthorizationRequestResolver.PROMPT_PARAMETER,
                        SilentAwareAuthorizationRequestResolver.PROMPT_NONE);
    }

    @Test
    void leavesAnInteractiveLoginWithoutPrompt() {
        MockHttpServletRequest request = new MockHttpServletRequest("GET",
                "/oauth2/authorization/grandtheory");
        request.getSession(true).setAttribute(
                MossSessionAttributes.SILENT_LOGIN, Boolean.FALSE);

        OAuth2AuthorizationRequest resolved = resolver.resolve(request);

        assertThat(resolved.getAdditionalParameters()).doesNotContainKey("prompt");
    }

    @Test
    void leavesARequestWithoutASessionWithoutPrompt() {
        OAuth2AuthorizationRequest resolved =
                resolver.resolve(new MockHttpServletRequest("GET",
                        "/oauth2/authorization/grandtheory"));

        assertThat(resolved.getAdditionalParameters()).doesNotContainKey("prompt");
    }

    private static OAuth2AuthorizationRequestResolver delegate() {
        return new OAuth2AuthorizationRequestResolver() {
            @Override
            public OAuth2AuthorizationRequest resolve(
                    jakarta.servlet.http.HttpServletRequest request) {
                return AUTHORIZATION_REQUEST;
            }

            @Override
            public OAuth2AuthorizationRequest resolve(
                    jakarta.servlet.http.HttpServletRequest request,
                    String clientRegistrationId) {
                return AUTHORIZATION_REQUEST;
            }
        };
    }
}
