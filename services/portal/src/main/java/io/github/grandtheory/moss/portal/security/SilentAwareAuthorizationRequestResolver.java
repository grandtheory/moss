package io.github.grandtheory.moss.portal.security;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.oauth2.client.web.OAuth2AuthorizationRequestResolver;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;

/**
 * 在本次登录被标记为静默探测时，给 GT 授权请求加 {@code prompt=none}。
 *
 * <p>不改变授权端点、client registration 或 PKCE；只是复制并补充
 * {@code additionalParameters}。普通登录不带任何 {@code prompt} 参数。
 */
final class SilentAwareAuthorizationRequestResolver implements OAuth2AuthorizationRequestResolver {

    static final String PROMPT_PARAMETER = "prompt";
    static final String PROMPT_NONE = "none";

    private final OAuth2AuthorizationRequestResolver delegate;

    SilentAwareAuthorizationRequestResolver(OAuth2AuthorizationRequestResolver delegate) {
        this.delegate = delegate;
    }

    @Override
    public OAuth2AuthorizationRequest resolve(HttpServletRequest request) {
        return customize(request, delegate.resolve(request));
    }

    @Override
    public OAuth2AuthorizationRequest resolve(
            HttpServletRequest request, String clientRegistrationId) {
        return customize(request, delegate.resolve(request, clientRegistrationId));
    }

    private static OAuth2AuthorizationRequest customize(
            HttpServletRequest request, OAuth2AuthorizationRequest authorizationRequest) {
        if (request == null || authorizationRequest == null) {
            return authorizationRequest;
        }
        HttpSession session = request.getSession(false);
        if (session == null
                || !Boolean.TRUE.equals(session.getAttribute(MossSessionAttributes.SILENT_LOGIN))) {
            return authorizationRequest;
        }
        Map<String, Object> parameters =
                new LinkedHashMap<>(authorizationRequest.getAdditionalParameters());
        parameters.put(PROMPT_PARAMETER, PROMPT_NONE);
        return OAuth2AuthorizationRequest.from(authorizationRequest)
                .additionalParameters(parameters)
                .build();
    }
}
