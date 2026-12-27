package io.github.grandtheory.moss.portal.web;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** T7：握手只接受已登录的 Moss 会话，并带出 principalId。 */
class MossHandshakeInterceptorTest {

    private final MossHandshakeInterceptor interceptor = new MossHandshakeInterceptor();

    @AfterEach
    void clearContext() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void rejectsAnAnonymousHandshake() {
        Map<String, Object> attributes = new HashMap<>();

        boolean accepted = interceptor.beforeHandshake(null, null, null, attributes);

        assertThat(accepted).isFalse();
        assertThat(attributes).isEmpty();
    }

    @Test
    void rejectsANonMossPrincipal() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken("someone", "n/a", List.of()));

        assertThat(interceptor.beforeHandshake(null, null, null, new HashMap<>())).isFalse();
    }

    @Test
    void acceptsAMossSessionAndCarriesThePrincipal() {
        MossOidcUser user = user();
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, "n/a", user.getAuthorities()));
        Map<String, Object> attributes = new HashMap<>();

        boolean accepted = interceptor.beforeHandshake(null, null, null, attributes);

        assertThat(accepted).isTrue();
        assertThat(attributes).containsEntry(MossHandshakeInterceptor.PRINCIPAL_ID, "p_test");
        assertThat(attributes).containsEntry(MossHandshakeInterceptor.USER, user);
    }

    private static MossOidcUser user() {
        Instant now = Instant.now();
        DefaultOidcUser delegate = new DefaultOidcUser(
                List.of(),
                new OidcIdToken("id-token", now, now.plusSeconds(300),
                        Map.of("sub", "prn_test", "name", "林知远")));
        return new MossOidcUser(delegate, identity(), null, "林知远");
    }

    private static PrincipalContext identity() {
        Tenant tenant = new Tenant("t_default", "Default", TenantStatus.ACTIVE);
        Principal principal = new Principal(
                "p_test", "t_default", PrincipalKind.HUMAN, null,
                "林知远", 30001, PrincipalStatus.ACTIVE);
        Workspace workspace = new Workspace(
                "ws_p_test", "t_default", "p_test",
                Workspace.relativePathFor("t_default", "p_test"), WorkspaceStatus.ACTIVE);
        Agent agent = new Agent(
                "main@p_test", "t_default", "p_test", AgentKind.MAIN,
                "Moss", AgentStatus.ACTIVE);
        return new PrincipalContext(tenant, principal, workspace, agent);
    }
}
