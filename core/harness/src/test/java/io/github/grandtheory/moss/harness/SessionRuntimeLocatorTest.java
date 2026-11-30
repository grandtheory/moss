package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Instant;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.SessionRuntimeLocator;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;

/** 归属链到绝对路径的解析，以及停用/错配时的拒绝。 */
class SessionRuntimeLocatorTest {

    private static final Instant NOW = Instant.parse("2026-11-29T08:00:00Z");

    @TempDir
    Path storageRoot;

    private final InMemoryTenantStore tenants =
            new InMemoryTenantStore(new Tenant("t_default", "Default", TenantStatus.ACTIVE));
    private final InMemoryPrincipalStore principals = new InMemoryPrincipalStore();
    private final InMemoryWorkspaceStore workspaces = new InMemoryWorkspaceStore();
    private final InMemoryAgentCatalog agents = new InMemoryAgentCatalog();
    private final InMemorySessionStore sessions = new InMemorySessionStore();

    @Test
    void resolvesAllRuntimePathsFromOwnership() {
        fixtures(PrincipalStatus.ACTIVE, SessionStatus.ACTIVE);

        RuntimeLocation location = locator().locate("s_1").orElseThrow();

        Path root = storageRoot.resolve("tenants/t_default/principals/p_1").toAbsolutePath();
        assertThat(location.osUid()).isEqualTo(30000);
        assertThat(location.principalRoot()).isEqualTo(root);
        assertThat(location.workspaceRoot()).isEqualTo(root.resolve("workspace"));
        assertThat(location.sessionsRoot()).isEqualTo(root.resolve("sessions"));
        assertThat(location.tmpRoot()).isEqualTo(root.resolve("tmp"));
        assertThat(location.homeRoot()).isEqualTo(root.resolve("home"));
        assertThat(location.dshHome()).isEqualTo(root.resolve(".dsh-home"));
        assertThat(location.patchFile()).isEqualTo(root.resolve("session-root.patch.yml"));
    }

    @Test
    void disabledPrincipalIsRejected() {
        fixtures(PrincipalStatus.DISABLED, SessionStatus.ACTIVE);
        assertThat(locator().locate("s_1")).isEmpty();
    }

    @Test
    void endedSessionIsRejected() {
        fixtures(PrincipalStatus.ACTIVE, SessionStatus.ENDED);
        assertThat(locator().locate("s_1")).isEmpty();
    }

    @Test
    void disabledAgentIsRejected() {
        fixtures(PrincipalStatus.ACTIVE, SessionStatus.ACTIVE);
        agents.save(new Agent(
                "main@p_1", "t_default", "p_1", AgentKind.MAIN, "main", AgentStatus.DISABLED));

        assertThat(locator().locate("s_1")).isEmpty();
    }

    @Test
    void suspendedTenantIsRejected() {
        fixtures(PrincipalStatus.ACTIVE, SessionStatus.ACTIVE);
        tenants.put(new Tenant("t_default", "Default", TenantStatus.SUSPENDED));

        assertThat(locator().locate("s_1")).isEmpty();
    }

    @Test
    void workspaceBelongingToAnotherPrincipalIsRejected() {
        fixtures(PrincipalStatus.ACTIVE, SessionStatus.ACTIVE);
        workspaces.save(new Workspace(
                "ws_other", "t_default", "p_2",
                Workspace.relativePathFor("t_default", "p_2"), WorkspaceStatus.ACTIVE));
        sessions.save(new Session(
                "s_2",
                new SessionScope("t_default", "p_1", "ws_other", "main@p_1"),
                SessionStatus.ACTIVE, NOW));

        assertThat(locator().locate("s_2")).isEmpty();
    }

    private SessionRuntimeLocator locator() {
        return new SessionRuntimeLocator(
                sessions, tenants, principals, workspaces, agents, storageRoot);
    }

    private void fixtures(PrincipalStatus principalStatus, SessionStatus sessionStatus) {
        Principal principal = new Principal(
                "p_1", "t_default", PrincipalKind.HUMAN, null, "Alice",
                30000, principalStatus);
        principals.save(principal);
        workspaces.save(new Workspace(
                "ws_p_1", "t_default", "p_1",
                Workspace.relativePathFor("t_default", "p_1"), WorkspaceStatus.ACTIVE));
        agents.save(new Agent(
                "main@p_1", "t_default", "p_1", AgentKind.MAIN, "main", AgentStatus.ACTIVE));
        sessions.save(new Session(
                "s_1",
                new SessionScope("t_default", "p_1", "ws_p_1", "main@p_1"),
                sessionStatus, NOW));
    }
}
