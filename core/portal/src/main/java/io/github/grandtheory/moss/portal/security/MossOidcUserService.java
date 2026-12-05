package io.github.grandtheory.moss.portal.security;

import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtException;
import org.springframework.security.oauth2.jwt.JwtValidationException;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** ID token 交给 Spring 校验；access token 由 Moss 再校验、准入、映射 Principal。 */
public final class MossOidcUserService implements
        org.springframework.security.oauth2.client.userinfo.OAuth2UserService<OidcUserRequest, OidcUser> {

    private final OidcUserService delegate = new OidcUserService();
    private final MossAccessTokenValidator validator;
    private final MossAssembly assembly;
    private final MossPortalProperties properties;

    public MossOidcUserService(
            MossAccessTokenValidator validator,
            MossAssembly assembly,
            MossPortalProperties properties) {
        this.validator = validator;
        this.assembly = assembly;
        this.properties = properties;
    }

    @Override
    public OidcUser loadUser(OidcUserRequest userRequest)
            throws OAuth2AuthenticationException {
        OidcUser oidc = delegate.loadUser(userRequest);
        Jwt access;
        try {
            access = validator.validate(userRequest.getAccessToken().getTokenValue());
        } catch (JwtValidationException failure) {
            boolean denied = failure.getErrors().stream()
                    .anyMatch(error -> "access_denied".equals(error.getErrorCode()));
            throw new OAuth2AuthenticationException(new OAuth2Error(
                    denied ? "access_denied" : "invalid_token",
                    denied ? "这个账号没有 Moss 的访问权限"
                            : "Grand Theory access token 校验失败",
                    null));
        } catch (JwtException failure) {
            throw new OAuth2AuthenticationException(new OAuth2Error(
                    "invalid_token", "Grand Theory access token 校验失败", null));
        }
        String sub = access.getSubject();
        if (sub == null || sub.isBlank()
                || !properties.requireAllowedSub().equals(sub)) {
            throw new OAuth2AuthenticationException(new OAuth2Error(
                    "access_denied", "这个账号没有 Moss 的访问权限", null));
        }
        String name = blankToNull(access.getClaimAsString("name"));
        try {
            PrincipalContext identity = assembly.server().resolve(
                    properties.tenantId(), "grandtheory", sub, name);
            return new MossOidcUser(oidc, identity, access, name);
        } catch (TenancyAccessException failure) {
            throw new OAuth2AuthenticationException(new OAuth2Error(
                    "access_denied", "Principal 不存在或已停用", null));
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
