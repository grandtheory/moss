package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Date;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.JwtValidationException;

import com.nimbusds.jose.JOSEException;
import com.nimbusds.jose.JWSAlgorithm;
import com.nimbusds.jose.JWSHeader;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.JWKSet;
import com.nimbusds.jose.jwk.RSAKey;
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator;
import com.nimbusds.jwt.JWTClaimsSet;
import com.nimbusds.jwt.SignedJWT;
import com.sun.net.httpserver.HttpServer;

/** T2：access token 的 iss / aud / principal_type / roles / exp 判定。 */
class MossAccessTokenValidatorTest {

    private HttpServer jwksServer;
    private RSAKey key;
    private String issuer;
    private MossAccessTokenValidator validator;

    @BeforeEach
    void startJwks() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("test").generate();
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        jwksServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jwksServer.createContext("/oauth2/jwks", exchange -> {
            byte[] body = jwks.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        jwksServer.start();
        issuer = "http://127.0.0.1:" + jwksServer.getAddress().getPort();
        validator = new MossAccessTokenValidator(issuer, "moss", "moss");
    }

    @AfterEach
    void stopJwks() {
        jwksServer.stop(0);
    }

    @Test
    void acceptsAHumanTokenWithTheMossAudienceAndRole() {
        var jwt = validator.validate(token(claims().build()));

        assertThat(jwt.getSubject()).isEqualTo("prn_test");
        assertThat(jwt.getClaimAsString("name")).isEqualTo("林知远");
    }

    @Test
    void rejectsAnotherAudience() {
        assertThatThrownBy(() -> validator.validate(token(
                claims().audience(List.of("another-system")).build())))
                .isInstanceOf(JwtValidationException.class)
                .hasMessageContaining("audience");
    }

    @Test
    void rejectsANonHumanPrincipal() {
        assertThatThrownBy(() -> validator.validate(token(
                claims().claim("principal_type", "service").build())))
                .isInstanceOf(JwtValidationException.class)
                .hasMessageContaining("human");
    }

    @Test
    void rejectsAMissingRole() {
        assertThatThrownBy(() -> validator.validate(token(
                claims().claim("roles", List.of("viewer")).build())))
                .isInstanceOf(JwtValidationException.class)
                .hasMessageContaining("moss");
    }

    @Test
    void rejectsAWrongIssuer() {
        assertThatThrownBy(() -> validator.validate(token(
                claims().issuer("https://id.evil.example").build())))
                .isInstanceOf(JwtValidationException.class);
    }

    @Test
    void rejectsAnExpiredToken() {
        JWTClaimsSet expired = claims()
                .issueTime(Date.from(Instant.now().minusSeconds(600)))
                .expirationTime(Date.from(Instant.now().minusSeconds(300)))
                .build();
        assertThatThrownBy(() -> validator.validate(token(expired)))
                .isInstanceOf(JwtValidationException.class);
    }

    private JWTClaimsSet.Builder claims() {
        Instant now = Instant.now();
        return new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject("prn_test")
                .audience("moss")
                .claim("principal_type", "human")
                .claim("roles", List.of("moss"))
                .claim("name", "林知远")
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)));
    }

    private String token(JWTClaimsSet claims) {
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(),
                    claims);
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException failure) {
            throw new IllegalStateException(failure);
        }
    }
}
