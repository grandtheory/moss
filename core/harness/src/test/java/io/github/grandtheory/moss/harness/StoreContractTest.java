package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;

/** 同一套 store 契约分别跑内存与 PG。 */
abstract class StoreContractTest {

    private static final Instant NOW = Instant.parse("2026-11-30T00:00:00Z");

    interface StoreFixture extends AutoCloseable {
        @Override
        void close();

        String tenantId();

        TenantStore tenants();

        PrincipalStore principals();

        WorkspaceStore workspaces();

        AgentCatalog agents();

        AgentDefinitionCatalog definitions();

        SessionStore sessions();

        SessionModelSelectionStore modelSelections();

        UidAllocator uids();
    }

    protected abstract StoreFixture fixture();

    @Test
    void principalAndIdentityRoundTrip() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_contract"), identity(stores, "p_contract", "cli", "acct_contract"));

            assertThat(stores.principals().findByIdentity(
                    stores.tenantId(), "cli", "acct_contract")).contains(principal);
            assertThat(stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_loser"),
                    identity(stores, "p_loser", "cli", "acct_contract")))
                    .isEqualTo(principal);
            assertThat(stores.principals().find(stores.tenantId(), "p_loser")).isEmpty();
            assertThat(stores.principals().listByTenant(stores.tenantId())).hasSize(1);

            stores.principals().bindIdentity(
                    identity(stores, principal.principalId(), "feishu", "on_contract"));
            assertThat(stores.principals().listIdentities(
                    stores.tenantId(), principal.principalId()))
                    .extracting(PrincipalIdentity::provider)
                    .containsExactly("cli", "feishu");
        }
    }

    @Test
    void principalListingStartsEmptyAndIncludesSavedPrincipals() {
        try (var stores = fixture()) {
            assertThat(stores.principals().listByTenant(stores.tenantId())).isEmpty();
            stores.tenants().ensure(tenant(stores));

            Principal alice = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_list_alice"),
                    identity(stores, "p_list_alice", "cli", "acct_list_alice"));
            Principal bob = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_list_bob"),
                    identity(stores, "p_list_bob", "feishu", "on_list_bob"));

            assertThat(stores.principals().listByTenant(stores.tenantId()))
                    .containsExactlyInAnyOrder(alice, bob);
        }
    }

    @Test
    void workspaceAndAgentUniqueness() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_owner"), identity(stores, "p_owner", "cli", "acct_owner"));

            Workspace workspace = workspace(stores, "ws_owner", principal.principalId());
            stores.workspaces().save(workspace);
            assertThat(stores.workspaces().findById("ws_owner")).contains(workspace);
            assertThat(stores.workspaces().findByPrincipal(
                    stores.tenantId(), principal.principalId())).contains(workspace);
            assertThatThrownBy(() -> stores.workspaces().save(
                    workspace(stores, "ws_other", principal.principalId())))
                    .isInstanceOf(RuntimeException.class);
            assertThat(stores.workspaces().findByPrincipal(
                    stores.tenantId(), principal.principalId())).contains(workspace);

            Agent main = agent(stores, "main@" + principal.principalId(), principal.principalId());
            stores.agents().save(main);
            assertThat(stores.agents().find(stores.tenantId(), main.agentId())).contains(main);
            assertThat(stores.agents().listByPrincipal(
                    stores.tenantId(), principal.principalId())).containsExactly(main);
            assertThatThrownBy(() -> stores.agents().save(
                    agent(stores, "second@" + principal.principalId(), principal.principalId())))
                    .isInstanceOf(RuntimeException.class);
            assertThat(stores.agents().listByPrincipal(
                    stores.tenantId(), principal.principalId())).containsExactly(main);
        }
    }

    @Test
    void saveRejectsSameIdFromAnotherTenant() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            String otherTenant = stores.tenantId() + "_other";
            stores.tenants().ensure(new Tenant(otherTenant, "Other", TenantStatus.ACTIVE));

            Principal owner = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_cross_owner"),
                    identity(stores, "p_cross_owner", "cli", "acct_cross_owner"));
            Principal other = stores.principals().saveHumanWithIdentity(
                    new Principal("p_cross_other", otherTenant, PrincipalKind.HUMAN, null, "Other",
                            stores.uids().allocate(), PrincipalStatus.ACTIVE),
                    new PrincipalIdentity(otherTenant, "p_cross_other",
                            "cli", "acct_cross_other"));

            assertThatThrownBy(() -> stores.principals().saveHumanWithIdentity(
                    new Principal("p_cross_owner", otherTenant, PrincipalKind.HUMAN, null, "Dup",
                            stores.uids().allocate(), PrincipalStatus.ACTIVE),
                    new PrincipalIdentity(otherTenant, "p_cross_owner",
                            "feishu", "on_cross_owner")))
                    .isInstanceOf(RuntimeException.class);
            assertThat(stores.principals().find(stores.tenantId(), "p_cross_owner"))
                    .contains(owner);

            Workspace ownerWorkspace = workspace(stores, "ws_shared", owner.principalId());
            stores.workspaces().save(ownerWorkspace);
            Workspace otherWorkspace = new Workspace(
                    "ws_shared", otherTenant, other.principalId(),
                    Workspace.relativePathFor(otherTenant, other.principalId()),
                    WorkspaceStatus.ACTIVE);
            assertThatThrownBy(() -> stores.workspaces().save(otherWorkspace))
                    .isInstanceOf(RuntimeException.class);
            assertThat(stores.workspaces().findById("ws_shared")).contains(ownerWorkspace);

            Agent ownerAgent = agent(stores, "agent_shared", owner.principalId());
            stores.agents().save(ownerAgent);
            Agent otherAgent = new Agent(
                    "agent_shared", otherTenant, other.principalId(),
                    AgentKind.MAIN, "main", AgentStatus.ACTIVE);
            assertThatThrownBy(() -> stores.agents().save(otherAgent))
                    .isInstanceOf(RuntimeException.class);
            assertThat(stores.agents().find(stores.tenantId(), "agent_shared"))
                    .contains(ownerAgent);
            assertThat(stores.agents().find(otherTenant, "agent_shared")).isEmpty();
        }
    }

    @Test
    void sessionLifecycle() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_session"), identity(stores, "p_session", "cli", "acct_session"));
            stores.workspaces().save(workspace(stores, "ws_session", principal.principalId()));
            stores.agents().save(agent(stores, "main@" + principal.principalId(), principal.principalId()));
            SessionScope scope = new SessionScope(
                    stores.tenantId(), principal.principalId(),
                    "ws_session", "main@" + principal.principalId());

            Session first = stores.sessions().findOrCreate(scope, "s_contract_1", NOW);
            assertThat(first.sessionId()).isEqualTo("s_contract_1");
            assertThat(stores.sessions().findOrCreate(scope, "s_other", NOW.plusSeconds(1)))
                    .extracting(Session::sessionId).isEqualTo("s_contract_1");
            assertThat(stores.sessions().findLatestResumable(scope)).contains(first);

            stores.sessions().touch("s_contract_1", NOW.plusSeconds(5));
            assertThat(stores.sessions().find("s_contract_1")).get()
                    .extracting(Session::lastActiveAt).isEqualTo(NOW.plusSeconds(5));

            stores.sessions().save(new Session(
                    "s_contract_1", scope, SessionStatus.ENDED, NOW.plusSeconds(9)));
            assertThat(stores.sessions().find("s_contract_1")).get()
                    .extracting(Session::status).isEqualTo(SessionStatus.ENDED);
            stores.sessions().touch("s_contract_1", NOW.plusSeconds(10));
            stores.sessions().save(new Session(
                    "s_contract_1", scope, SessionStatus.ACTIVE, NOW.plusSeconds(11)));
            assertThat(stores.sessions().find("s_contract_1")).get()
                    .extracting(Session::status).isEqualTo(SessionStatus.ENDED);

            assertThat(stores.sessions().findOrCreate(scope, "s_contract_2", NOW.plusSeconds(12))
                    .sessionId()).isEqualTo("s_contract_2");
        }
    }

    @Test
    void agentDefinitionRoundTripAndScopedLookup() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_definition"),
                    identity(stores, "p_definition", "cli", "acct_definition"));
            stores.workspaces().save(workspace(stores, "ws_definition", principal.principalId()));
            Agent main = agent(stores, "main@" + principal.principalId(), principal.principalId());
            stores.agents().save(main);

            AgentDefinition definition = new AgentDefinition(
                    stores.tenantId(), principal.principalId(), main.agentId(),
                    new ModelSelection("xiaomi", "mimo-v2.6-flash", "high"),
                    "偏直接", "按需追问");
            stores.definitions().save(definition);
            assertThat(stores.definitions().find(
                    stores.tenantId(), principal.principalId(), main.agentId()))
                    .contains(definition);

            // 作用域外查不到：跨租户、跨 Principal。
            assertThat(stores.definitions().find(
                    stores.tenantId() + "_other", principal.principalId(), main.agentId()))
                    .isEmpty();
            assertThat(stores.definitions().find(
                    stores.tenantId(), "p_definition_other", main.agentId()))
                    .isEmpty();

            AgentDefinition updated = new AgentDefinition(
                    stores.tenantId(), principal.principalId(), main.agentId(),
                    new ModelSelection("xiaomi", "mimo-v2.6-pro", null),
                    "更正式", "");
            stores.definitions().save(updated);
            assertThat(stores.definitions().find(
                    stores.tenantId(), principal.principalId(), main.agentId()))
                    .contains(updated);

            AgentDefinition ghost = new AgentDefinition(
                    stores.tenantId(), principal.principalId(), "ghost@" + principal.principalId(),
                    new ModelSelection("xiaomi", "mimo-v2.6-flash", null), "", "");
            assertThatThrownBy(() -> stores.definitions().save(ghost))
                    .isInstanceOf(RuntimeException.class);
            assertThat(stores.definitions().find(
                    stores.tenantId(), principal.principalId(), main.agentId()))
                    .contains(updated);
        }
    }

    @Test
    void sessionModelSelectionRoundTripAndIsolation() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_selection"),
                    identity(stores, "p_selection", "cli", "acct_selection"));
            stores.workspaces().save(workspace(stores, "ws_selection", principal.principalId()));
            stores.agents().save(
                    agent(stores, "main@" + principal.principalId(), principal.principalId()));
            SessionScope scope = new SessionScope(
                    stores.tenantId(), principal.principalId(),
                    "ws_selection", "main@" + principal.principalId());
            String first = stores.sessions()
                    .findOrCreate(scope, "s_selection_1", NOW).sessionId();

            // 同一 scope 只会有一个 open session；隔离用另一个 Principal 的 Session。
            Principal other = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_selection_other"),
                    identity(stores, "p_selection_other", "cli", "acct_selection_other"));
            stores.workspaces().save(
                    workspace(stores, "ws_selection_other", other.principalId()));
            stores.agents().save(
                    agent(stores, "main@" + other.principalId(), other.principalId()));
            SessionScope otherScope = new SessionScope(
                    stores.tenantId(), other.principalId(),
                    "ws_selection_other", "main@" + other.principalId());
            String second = stores.sessions()
                    .findOrCreate(otherScope, "s_selection_2", NOW).sessionId();

            assertThat(stores.modelSelections().find(first)).isEmpty();
            ModelSelection selection = new ModelSelection("xiaomi", "mimo-v2.6-pro", "high");
            stores.modelSelections().save(first, selection);
            assertThat(stores.modelSelections().find(first)).contains(selection);
            assertThat(stores.modelSelections().find(second)).isEmpty();

            ModelSelection changed = new ModelSelection("test-provider", "test-model", null);
            stores.modelSelections().save(first, changed);
            assertThat(stores.modelSelections().find(first)).contains(changed);

            assertThatThrownBy(() -> stores.modelSelections().save("s_unknown_session", changed))
                    .isInstanceOf(RuntimeException.class);
        }
    }

    private static Tenant tenant(StoreFixture stores) {
        return new Tenant(stores.tenantId(), "Contract", TenantStatus.ACTIVE);
    }

    private static Principal principal(StoreFixture stores, String id) {
        return new Principal(id, stores.tenantId(), PrincipalKind.HUMAN, null, "Contract",
                stores.uids().allocate(), PrincipalStatus.ACTIVE);
    }

    private static PrincipalIdentity identity(
            StoreFixture stores, String principalId, String provider, String externalId) {
        return new PrincipalIdentity(stores.tenantId(), principalId, provider, externalId);
    }

    private static Workspace workspace(StoreFixture stores, String id, String principalId) {
        return new Workspace(id, stores.tenantId(), principalId,
                Workspace.relativePathFor(stores.tenantId(), principalId), WorkspaceStatus.ACTIVE);
    }

    private static Agent agent(StoreFixture stores, String id, String principalId) {
        return new Agent(id, stores.tenantId(), principalId, AgentKind.MAIN, "main",
                AgentStatus.ACTIVE);
    }
}
