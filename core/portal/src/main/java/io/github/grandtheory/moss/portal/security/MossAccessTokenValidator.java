package io.github.grandtheory.moss.portal.security;

import java.util.ArrayList;
import java.util.List;

import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

/** 校验 Grand Theory 的 access token：iss / aud=moss / exp / human / roles。 */
public final class MossAccessTokenValidator {

    private final String audience;
    private final String requiredRole;
    private final NimbusJwtDecoder decoder;

    public MossAccessTokenValidator(String issuer, String audience, String requiredRole) {
        this.audience = audience;
        this.requiredRole = requiredRole;
        String base = issuer.endsWith("/") ? issuer.substring(0, issuer.length() - 1) : issuer;
        this.decoder = NimbusJwtDecoder.withJwkSetUri(base + "/oauth2/jwks").build();
        OAuth2TokenValidator<Jwt> defaults = JwtValidators.createDefaultWithIssuer(issuer);
        OAuth2TokenValidator<Jwt> claims = token -> {
            List<OAuth2Error> errors = new ArrayList<>();
            if (!token.getAudience().contains(audience)) {
                errors.add(new OAuth2Error(
                        "invalid_token", "令牌 audience 不是 " + audience, null));
            }
            if (!"human".equals(token.getClaimAsString("principal_type"))) {
                errors.add(new OAuth2Error(
                        "access_denied", "令牌不是 human principal", null));
            }
            List<String> roles = token.getClaimAsStringList("roles");
            if (roles == null || !roles.contains(requiredRole)) {
                errors.add(new OAuth2Error(
                        "access_denied", "缺少 " + requiredRole + " 角色", null));
            }
            return errors.isEmpty()
                    ? OAuth2TokenValidatorResult.success()
                    : OAuth2TokenValidatorResult.failure(errors);
        };
        this.decoder.setJwtValidator(
                new DelegatingOAuth2TokenValidator<>(defaults, claims));
    }

    public Jwt validate(String token) {
        return decoder.decode(token);
    }
}
