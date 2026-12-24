package io.github.grandtheory.moss.portal.security;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Date;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.core.AuthorizationGrantType;
import org.springframework.security.oauth2.core.OAuth2AccessToken;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;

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

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.MossConfig;
import io.github.grandtheory.moss.harness.ToolGuardSettings;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** T2/A2：access token 校验后按 sub 映射 Principal；allowed-sub 之外拒绝。 */
class MossOidcUserServiceTest {

    @TempDir
    Path temp;

    private HttpServer server;
    private RSAKey key;
    private String issuer;
    private MossAssembly assembly;
    private MossOidcUserService service;

    @BeforeEach
    void startFakeIdentityProvider() throws Exception {
        key = new RSAKeyGenerator(2048).keyID("test").generate();
        String jwks = new JWKSet(key.toPublicJWK()).toString();
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oauth2/jwks", exchange -> respond(exchange, jwks));
        server.createContext("/userinfo", exchange -> respond(
                exchange, "{\"sub\":\"" + subFrom(exchange) + "\"}"));
        server.start();
        issuer = "http://127.0.0.1:" + server.getAddress().getPort();

        assembly = MossAssembly.open(new MossConfig(
                "t_default", "Default", "grandtheory", null, null,
                temp, false,
                new DshSettings(
                        "0.2.3-alpha.3", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                        temp, "XIAOMI_API_KEY",
                        Duration.ofSeconds(5), Duration.ofSeconds(2), List.of()),
                null,
                Duration.ofMinutes(1), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1),
                ToolGuardSettings.disabled(), Map.of()));
        service = new MossOidcUserService(
                new MossAccessTokenValidator(issuer, "moss", "moss"),
                assembly,
                properties(temp));
    }

    @AfterEach
    void stop() {
        if (assembly != null) {
            assembly.close();
        }
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void mapsTheSubToAPrincipalAndKeepsTheFeishuName() {
        MossOidcUser user = (MossOidcUser) service.loadUser(request("prn_test"));

        PrincipalContext identity = user.identity();
        assertThat(identity.principal().principalId()).startsWith("p_");
        assertThat(identity.principal().displayName()).isEqualTo("林知远");
        assertThat(user.displayName()).isEqualTo("林知远");
        assertThat(identity.workspace().principalId())
                .isEqualTo(identity.principal().principalId());
        assertThat(identity.agent().kind().name()).isEqualTo("MAIN");
    }

    @Test
    void reusesTheSamePrincipalOnASecondLogin() {
        PrincipalContext first = ((MossOidcUser) service.loadUser(request("prn_test"))).identity();
        PrincipalContext second = ((MossOidcUser) service.loadUser(request("prn_test"))).identity();

        assertThat(second.principal().principalId())
                .isEqualTo(first.principal().principalId());
        assertThat(second.workspace().workspaceId())
                .isEqualTo(first.workspace().workspaceId());
    }

    @Test
    void admitsOnlyTheAllowlistedSub() {
        assertThatThrownBy(() -> service.loadUser(request("prn_other")))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(failure -> assertThat(
                        ((OAuth2AuthenticationException) failure).getError().getErrorCode())
                        .isEqualTo("access_denied"));
    }

    @Test
    void createsADistinctPrincipalForEveryGrantedSubWhenNoAllowlistIsSet() {
        MossOidcUserService open = new MossOidcUserService(
                new MossAccessTokenValidator(issuer, "moss", "moss"),
                assembly, properties(temp, ""));

        PrincipalContext first = ((MossOidcUser) open.loadUser(request("prn_alice"))).identity();
        PrincipalContext second = ((MossOidcUser) open.loadUser(request("prn_bob"))).identity();

        assertThat(first.principal().principalId()).startsWith("p_");
        assertThat(second.principal().principalId()).startsWith("p_");
        assertThat(second.principal().principalId())
                .isNotEqualTo(first.principal().principalId());
        assertThat(second.principal().osUid())
                .isNotEqualTo(first.principal().osUid());
    }

    @Test
    void rejectsATokenWithoutTheMossRoleAsAccessDenied() {
        assertThatThrownBy(() -> service.loadUser(request(
                "prn_test", "林知远", List.of("viewer"), "human")))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(failure -> assertThat(
                        ((OAuth2AuthenticationException) failure).getError().getErrorCode())
                        .isEqualTo("access_denied"));
    }

    @Test
    void rejectsANonHumanTokenAsAccessDenied() {
        assertThatThrownBy(() -> service.loadUser(request(
                "prn_test", "林知远", List.of("moss"), "service")))
                .isInstanceOf(OAuth2AuthenticationException.class)
                .satisfies(failure -> assertThat(
                        ((OAuth2AuthenticationException) failure).getError().getErrorCode())
                        .isEqualTo("access_denied"));
    }

    @Test
    void fallsBackWhenTheNameClaimIsMissing() {
        MossOidcUser user = (MossOidcUser) service.loadUser(request("prn_test", null));

        assertThat(user.displayName()).isNull();
        assertThat(user.identity().principal().displayName()).isNotBlank();
    }

    private OidcUserRequest request(String sub) {
        return request(sub, "林知远");
    }

    private OidcUserRequest request(String sub, String name) {
        return request(sub, name, List.of("moss"), "human");
    }

    private OidcUserRequest request(
            String sub, String name, List<String> roles, String principalType) {
        Instant now = Instant.now();
        OAuth2AccessToken access = new OAuth2AccessToken(
                OAuth2AccessToken.TokenType.BEARER,
                token(sub, name, roles, principalType),
                now, now.plusSeconds(600));
        OidcIdToken idToken = new OidcIdToken(
                "id-token", now, now.plusSeconds(600), Map.of("sub", sub));
        return new OidcUserRequest(registration(), access, idToken);
    }

    private ClientRegistration registration() {
        return ClientRegistration.withRegistrationId("grandtheory")
                .clientId("moss-web")
                .clientSecret("test")
                .authorizationGrantType(AuthorizationGrantType.AUTHORIZATION_CODE)
                .redirectUri("{baseUrl}/login/oauth2/code/grandtheory")
                .scope("openid", "profile")
                .authorizationUri(issuer + "/oauth2/authorize")
                .tokenUri(issuer + "/oauth2/token")
                .jwkSetUri(issuer + "/oauth2/jwks")
                .userInfoUri(issuer + "/userinfo")
                .userNameAttributeName("sub")
                .issuerUri(issuer)
                .build();
    }

    private String token(
            String sub, String name, List<String> roles, String principalType) {
        Instant now = Instant.now();
        JWTClaimsSet.Builder claims = new JWTClaimsSet.Builder()
                .issuer(issuer)
                .subject(sub)
                .audience("moss")
                .claim("principal_type", principalType)
                .claim("roles", roles)
                .issueTime(Date.from(now))
                .expirationTime(Date.from(now.plusSeconds(600)));
        if (name != null) {
            claims.claim("name", name);
        }
        try {
            SignedJWT jwt = new SignedJWT(
                    new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("test").build(),
                    claims.build());
            jwt.sign(new RSASSASigner(key));
            return jwt.serialize();
        } catch (JOSEException failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** userinfo 的 sub 必须与 ID token 一致，否则 Spring 先报 invalid_user_info_response。 */
    private static String subFrom(com.sun.net.httpserver.HttpExchange exchange) {
        String authorization = exchange.getRequestHeaders().getFirst("Authorization");
        if (authorization == null || !authorization.startsWith("Bearer ")) {
            return "prn_test";
        }
        try {
            return SignedJWT.parse(authorization.substring(7))
                    .getJWTClaimsSet().getSubject();
        } catch (java.text.ParseException failure) {
            return "prn_test";
        }
    }

    private static void respond(
            com.sun.net.httpserver.HttpExchange exchange, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(200, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static MossPortalProperties properties(Path temp) {
        return properties(temp, "prn_test");
    }

    private static MossPortalProperties properties(Path temp, String allowedSub) {
        return new MossPortalProperties(
                "t_default", "Default", allowedSub, "moss", "moss",
                "http://localhost:8080", Duration.ofDays(7),
                new MossPortalProperties.Host(
                        "moss-web", List.of("dsh"), temp, temp, temp,
                        "127.0.0.1", 0, Duration.ofMinutes(30), Duration.ofMinutes(1),
                        Duration.ofSeconds(240), List.of(), 5, 2),
                new MossPortalProperties.Storage(temp, "off"),
                new MossPortalProperties.Dsh(
                        null, null, null, null, temp, null, null, null, List.of()),
                new MossPortalProperties.Db(null, null, null, 10),
                new MossPortalProperties.Android(null, List.of()),
                new MossPortalProperties.ToolGuard(
                        false, false, Duration.ofMinutes(5), null),
                null
            );
    }
}
