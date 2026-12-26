package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.application.port.AssignmentStore;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.application.port.NotificationStore;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.PromptPreferencesStore;
import io.github.grandtheory.moss.application.port.ResultPackStore;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.NotificationDelivery;
import io.github.grandtheory.moss.domain.NotificationDevice;
import io.github.grandtheory.moss.domain.NotificationEvent;
import io.github.grandtheory.moss.domain.NotificationEventKind;
import io.github.grandtheory.moss.domain.NotificationPairing;
import io.github.grandtheory.moss.domain.NotificationPairingStatus;
import io.github.grandtheory.moss.domain.NotificationTargetType;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.PromptLanguage;
import io.github.grandtheory.moss.domain.PromptPreferences;
import io.github.grandtheory.moss.domain.ResponseStyle;
import io.github.grandtheory.moss.domain.FormattingStyle;
import io.github.grandtheory.moss.domain.ResultPack;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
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

        TaskStore tasks();

        PromptPreferencesStore promptPreferences();

        AssignmentStore assignments();

        AttentionStore attention();

        ResultPackStore results();

        NotificationStore notifications();

        SessionEventStore events();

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
    void notificationStorePersistsPairingsDevicesEventsAndDeliveries() {
        try (var stores = fixture()) {
            NotificationPairing pairing = new NotificationPairing(
                    "pr_contract", stores.tenantId(), "p_contract",
                    "a".repeat(64), NotificationPairingStatus.PENDING, null,
                    NOW, NOW.plusSeconds(300), null);
            stores.notifications().savePairing(pairing);
            assertThat(stores.notifications().findPairing("pr_contract")).contains(pairing);
            assertThat(stores.notifications().findPairingByCodeHash("a".repeat(64)))
                    .contains(pairing);

            NotificationDevice device = new NotificationDevice(
                    "dev_contract", stores.tenantId(), "p_contract", "Android 手机",
                    "b".repeat(64), true, null, null, NOW);
            NotificationPairing paired = pairing.withStatus(
                    NotificationPairingStatus.PAIRED, "dev_contract", NOW.plusSeconds(1));
            assertThat(stores.notifications().pairDevice(
                    device, paired, NOW.plusSeconds(1)))
                    .isEqualTo(NotificationStore.PairOutcome.PAIRED);
            assertThat(stores.notifications().pairDevice(
                    device, paired, NOW.plusSeconds(1)))
                    .isEqualTo(NotificationStore.PairOutcome.NOT_PENDING);
            // 迟到的配对状态写入不能把 PAIRED 回退成 PENDING。
            stores.notifications().savePairing(pairing);
            assertThat(stores.notifications().findDevice("dev_contract")).contains(device);
            assertThat(stores.notifications().findDeviceByTokenHash("b".repeat(64)))
                    .contains(device);
            assertThat(stores.notifications().findPairing("pr_contract")).contains(paired);
            assertThat(stores.notifications().findLatestPairing(
                    stores.tenantId(), "p_contract")).contains(paired);
            assertThat(stores.notifications().listDevices(stores.tenantId(), "p_contract"))
                    .containsExactly(device);

            NotificationEvent event = new NotificationEvent(
                    "ntf_contract", stores.tenantId(), "p_contract", "evt_source_1",
                    NotificationEventKind.MAIN_COMPLETED, "主会话已完成", "本轮已完成。",
                    NotificationTargetType.MAIN, "s_main", null, NOW.plusSeconds(2));
            NotificationDelivery row = NotificationDelivery.pending(
                    "ntf_contract", "dev_contract", NOW.plusSeconds(2));
            assertThat(stores.notifications().createEvent(event, List.of(row))).isTrue();
            assertThat(stores.notifications().createEvent(event, List.of(row))).isFalse();
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.minusSeconds(60)))
                    .extracting(message -> message.eventId(), message -> message.kind())
                    .containsExactly(org.assertj.core.groups.Tuple.tuple(
                            "ntf_contract", NotificationEventKind.MAIN_COMPLETED));

            stores.notifications().markSent(
                    "dev_contract", List.of("ntf_contract"), NOW.plusSeconds(3));
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.minusSeconds(60))).hasSize(1);
            stores.notifications().markAcked(
                    "dev_contract", List.of("ntf_contract"), NOW.plusSeconds(4));
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.minusSeconds(60))).isEmpty();
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.plusSeconds(60))).isEmpty();

            NotificationEvent skipped = new NotificationEvent(
                    "ntf_skipped", stores.tenantId(), "p_contract", "evt_source_2",
                    NotificationEventKind.PROJECT_COMPLETED, "《项目》/《会话》已完成",
                    "摘要", NotificationTargetType.PROJECT, "s_worker", "t_1",
                    NOW.plusSeconds(5));
            assertThat(stores.notifications().createEvent(skipped,
                    List.of(NotificationDelivery.pending(
                            "ntf_skipped", "dev_contract", NOW.plusSeconds(5))))).isTrue();
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.minusSeconds(60)))
                    .extracting(message -> message.eventId())
                    .containsExactly("ntf_skipped");
            stores.notifications().markSkipped(
                    "ntf_skipped", "dev_contract", "OFFLINE", NOW.plusSeconds(6));
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.minusSeconds(60))).isEmpty();

            stores.notifications().prune(
                    NOW.plusSeconds(1000), NOW.plusSeconds(1000));
            assertThat(stores.notifications().pendingForDevice(
                    "dev_contract", NOW.minusSeconds(60))).isEmpty();
            assertThat(stores.notifications().findPairing("pr_contract")).isEmpty();

            assertThat(stores.notifications().deleteDevice(
                    stores.tenantId(), "p_contract", "dev_contract")).isTrue();
            assertThat(stores.notifications().findDevice("dev_contract")).isEmpty();
            assertThat(stores.notifications().deleteDevice(
                    stores.tenantId(), "p_contract", "dev_contract")).isFalse();
        }
    }

    @Test
    void notificationPairingIsAtomicUnderConcurrency() throws Exception {
        try (var stores = fixture()) {
            NotificationPairing pairing = new NotificationPairing(
                    "pr_race", stores.tenantId(), "p_race",
                    "e".repeat(64), NotificationPairingStatus.PENDING, null,
                    NOW, NOW.plusSeconds(300), null);
            stores.notifications().savePairing(pairing);
            NotificationDevice deviceA = new NotificationDevice(
                    "dev_race_a", stores.tenantId(), "p_race", "手机 A",
                    "c".repeat(64), true, null, null, NOW);
            NotificationDevice deviceB = new NotificationDevice(
                    "dev_race_b", stores.tenantId(), "p_race", "手机 B",
                    "d".repeat(64), true, null, null, NOW);
            NotificationPairing pairedA = pairing.withStatus(
                    NotificationPairingStatus.PAIRED, "dev_race_a", NOW.plusSeconds(1));
            NotificationPairing pairedB = pairing.withStatus(
                    NotificationPairingStatus.PAIRED, "dev_race_b", NOW.plusSeconds(1));
            CountDownLatch ready = new CountDownLatch(2);
            CountDownLatch go = new CountDownLatch(1);
            ExecutorService pool = Executors.newFixedThreadPool(2);
            try {
                Future<NotificationStore.PairOutcome> first = pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return stores.notifications().pairDevice(
                            deviceA, pairedA, NOW.plusSeconds(1));
                });
                Future<NotificationStore.PairOutcome> second = pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return stores.notifications().pairDevice(
                            deviceB, pairedB, NOW.plusSeconds(1));
                });
                assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                go.countDown();
                assertThat(List.of(first.get(5, TimeUnit.SECONDS),
                        second.get(5, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(
                                NotificationStore.PairOutcome.PAIRED,
                                NotificationStore.PairOutcome.NOT_PENDING);
            } finally {
                pool.shutdownNow();
            }
            assertThat(stores.notifications().listDevices(
                    stores.tenantId(), "p_race")).hasSize(1);
            assertThat(stores.notifications().findPairing("pr_race").orElseThrow().status())
                    .isEqualTo(NotificationPairingStatus.PAIRED);
        }
    }

    @Test
    void promptPreferencesArePrincipalScopedAndUpsert() {
        try (var stores = fixture()) {
            assertThat(stores.promptPreferences().find(stores.tenantId(), "p_prefs"))
                    .isEmpty();

            PromptPreferences first = new PromptPreferences(
                    stores.tenantId(), "p_prefs", ResponseStyle.STANDARD,
                    PromptLanguage.ZH, FormattingStyle.STANDARD,
                    "先给结论", "公共", null, null, null, NOW);
            stores.promptPreferences().save(first);
            assertThat(stores.promptPreferences().find(stores.tenantId(), "p_prefs"))
                    .contains(first);
            assertThat(stores.promptPreferences().find(stores.tenantId(), "p_other"))
                    .isEmpty();

            PromptPreferences second = new PromptPreferences(
                    stores.tenantId(), "p_prefs", ResponseStyle.DETAILED,
                    PromptLanguage.EN, FormattingStyle.MINIMAL,
                    null, null, "主会话", null, null, NOW.plusSeconds(1));
            stores.promptPreferences().save(second);
            assertThat(stores.promptPreferences().find(stores.tenantId(), "p_prefs"))
                    .contains(second);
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
            assertThat(first.title()).isNull();
            assertThat(first.lastReadSeq()).isZero();
            stores.sessions().updateTitle("s_contract_1", "排查登录回归");
            stores.sessions().updateLastReadSeq("s_contract_1", 42L);
            assertThat(stores.sessions().find("s_contract_1")).get()
                    .satisfies(session -> {
                        assertThat(session.title()).isEqualTo("排查登录回归");
                        assertThat(session.lastReadSeq()).isEqualTo(42L);
                    });
            stores.sessions().updateTitle("s_contract_1", "   ");
            assertThat(stores.sessions().find("s_contract_1")).get()
                    .extracting(Session::title).isNull();
            assertThat(stores.sessions().findOrCreate(scope, "s_other", NOW.plusSeconds(1)))
                    .extracting(Session::sessionId).isEqualTo("s_contract_1");
            assertThat(stores.sessions().findLatestResumable(scope))
                    .get().extracting(Session::sessionId).isEqualTo("s_contract_1");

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

            stores.sessions().save(new Session(
                    "s_contract_node", scope, SessionStatus.ENDED, NOW.plusSeconds(13),
                    SessionRole.WORKER, null, null, null, "node-a"));
            assertThat(stores.sessions().find("s_contract_node")).get()
                    .extracting(Session::nodeId).isEqualTo("node-a");
            stores.sessions().save(new Session(
                    "s_contract_2", scope, SessionStatus.ACTIVE, NOW.plusSeconds(14),
                    SessionRole.WORKER, null, null, null, "node-a"));
            assertThat(stores.sessions().find("s_contract_2")).get()
                    .extracting(Session::nodeId).isEqualTo("node-a");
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

    @Test
    void taskRoundTripAndArchiveListing() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_task"), identity(stores, "p_task", "cli", "acct_task"));
            Workspace workspace = workspace(stores, "ws_task", principal.principalId());
            stores.workspaces().save(workspace);

            Task task = task(stores, principal, workspace, "t_contract");
            stores.tasks().create(task);
            assertThat(stores.tasks().find("t_contract")).contains(task);
            assertThat(stores.tasks().list(
                    stores.tenantId(), principal.principalId(), ArchivedFilter.ALL))
                    .containsExactly(task);
            assertThat(stores.tasks().list(
                    stores.tenantId(), principal.principalId(), ArchivedFilter.HIDE))
                    .containsExactly(task);
            assertThat(stores.tasks().list(
                    stores.tenantId(), principal.principalId(), ArchivedFilter.ONLY))
                    .isEmpty();

            Task archived = new Task(task.taskId(), task.tenantId(), task.principalId(),
                    task.workspaceId(), task.title(), task.description(),
                    task.instructions(), task.relativePath(), task.createdAt(),
                    NOW.plusSeconds(10), NOW.plusSeconds(10));
            stores.tasks().update(archived);
            assertThat(stores.tasks().find("t_contract")).contains(archived);
            assertThat(stores.tasks().list(
                    stores.tenantId(), principal.principalId(), ArchivedFilter.HIDE))
                    .isEmpty();
            assertThat(stores.tasks().list(
                    stores.tenantId(), principal.principalId(), ArchivedFilter.ONLY))
                    .containsExactly(archived);
        }
    }

    @Test
    void attentionDedupeScopedToOpen() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_attention"),
                    identity(stores, "p_attention", "cli", "acct_attention"));
            AttentionItem first = attention(stores, principal, "att_contract", "dedupe_contract");
            AttentionItem duplicate = attention(stores, principal, "att_other", "dedupe_contract");

            assertThat(stores.attention().create(first)).isEqualTo(first);
            assertThat(stores.attention().create(duplicate).attentionId()).isEqualTo("att_contract");
            assertThat(stores.attention().list(stores.tenantId(), principal.principalId(),
                    AttentionQuery.open(10))).containsExactly(first);

            stores.attention().transition(
                    "att_contract", AttentionState.RESOLVED, "user", NOW.plusSeconds(5));
            assertThat(stores.attention().find("att_contract").get().state())
                    .isEqualTo(AttentionState.RESOLVED);
            assertThat(stores.attention().list(stores.tenantId(), principal.principalId(),
                    AttentionQuery.open(10))).isEmpty();
            assertThatThrownBy(() -> stores.attention().transition(
                    "att_contract", AttentionState.CANCELLED, "user", NOW.plusSeconds(6)))
                    .isInstanceOf(RuntimeException.class);

            AttentionItem reopened = attention(stores, principal, "att_reopened", "dedupe_contract");
            assertThat(stores.attention().create(reopened).attentionId())
                    .isEqualTo("att_reopened");
        }
    }

    @Test
    void resultPackUpsertsBySession() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_result"), identity(stores, "p_result", "cli", "acct_result"));
            Workspace workspace = workspace(stores, "ws_result", principal.principalId());
            stores.workspaces().save(workspace);
            stores.agents().save(agent(stores, "main@" + principal.principalId(), principal.principalId()));
            stores.tasks().create(task(stores, principal, workspace, "t_result"));
            SessionScope scope = new SessionScope(stores.tenantId(), principal.principalId(),
                    "ws_result", "main@" + principal.principalId());
            stores.sessions().adoptRoot(new Session(
                    "s_main_result", scope, SessionStatus.ACTIVE, NOW,
                    SessionRole.MAIN, null, null, null));
            stores.sessions().adoptWorker(new Session(
                    "s_worker_result", scope, SessionStatus.ACTIVE, NOW, SessionRole.WORKER,
                    "t_result", "s_main_result", "worker"));

            ResultPack first = result(stores, principal, "rp_1", "s_worker_result", "first");
            assertThat(stores.results().save(first)).isEqualTo(first);
            assertThat(stores.results().findBySession("s_worker_result")).contains(first);
            ResultPack second = result(stores, principal, "rp_2", "s_worker_result", "second");
            stores.results().save(second);
            assertThat(stores.results().findBySession("s_worker_result"))
                    .get().extracting(ResultPack::summary).isEqualTo("second");
            assertThat(stores.results().listByTask("t_result")).hasSize(1);
        }
    }

    /** session/created 的迟到采纳不能把已挂到 Task 的 Worker 覆盖回未归属。 */
    @Test
    void adoptRootKeepsLinkedWorker() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_link"), identity(stores, "p_link", "cli", "acct_link"));
            Workspace workspace = workspace(stores, "ws_link", principal.principalId());
            stores.workspaces().save(workspace);
            stores.agents().save(agent(stores, "main@" + principal.principalId(), principal.principalId()));
            stores.tasks().create(task(stores, principal, workspace, "t_link"));
            SessionScope scope = new SessionScope(stores.tenantId(), principal.principalId(),
                    "ws_link", "main@" + principal.principalId());

            stores.sessions().adoptRoot(new Session("s_main_link", scope, SessionStatus.ACTIVE,
                    NOW, SessionRole.MAIN, null, null, null));
            stores.sessions().adoptWorker(new Session("s_linked", scope, SessionStatus.ACTIVE,
                    NOW, SessionRole.WORKER, "t_link", "s_main_link", null, "node-a"));
            // 模拟同时到达的 entry 采纳：task/parent 都是 null。
            stores.sessions().adoptRoot(new Session("s_linked", scope, SessionStatus.ACTIVE,
                    NOW, SessionRole.WORKER, null, null, null));

            Session linked = stores.sessions().find("s_linked").orElseThrow();
            assertThat(linked.role()).isEqualTo(SessionRole.WORKER);
            assertThat(linked.taskId()).isEqualTo("t_link");
            assertThat(linked.parentSessionId()).isEqualTo("s_main_link");
            assertThat(linked.nodeId()).isEqualTo("node-a");
        }
    }

    @Test
    void sessionRolesAndEvents() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_roles"), identity(stores, "p_roles", "cli", "acct_roles"));
            Workspace workspace = workspace(stores, "ws_roles", principal.principalId());
            stores.workspaces().save(workspace);
            stores.agents().save(agent(stores, "main@" + principal.principalId(), principal.principalId()));
            stores.tasks().create(task(stores, principal, workspace, "t_roles"));
            SessionScope scope = new SessionScope(stores.tenantId(), principal.principalId(),
                    "ws_roles", "main@" + principal.principalId());

            Session main = new Session("s_main_roles", scope, SessionStatus.ACTIVE, NOW,
                    SessionRole.MAIN, null, null, null);
            Session worker = new Session("s_worker_roles", scope, SessionStatus.ACTIVE, NOW,
                    SessionRole.WORKER, "t_roles", "s_main_roles", "worker");
            stores.sessions().adoptRoot(main);
            stores.sessions().adoptWorker(worker);

            assertThat(stores.sessions().findMain(stores.tenantId(), principal.principalId()))
                    .contains(main);
            assertThat(stores.sessions().listByTask(
                    stores.tenantId(), principal.principalId(), "t_roles")).containsExactly(worker);
            assertThatThrownBy(() -> stores.sessions().adoptRoot(new Session(
                    "s_main_2", scope, SessionStatus.ACTIVE, NOW,
                    SessionRole.MAIN, null, null, null)))
                    .isInstanceOf(RuntimeException.class);

            SessionEvent event = new SessionEvent(0, "evt_contract", stores.tenantId(),
                    principal.principalId(), "t_roles", "s_worker_roles",
                    SessionEventType.TURN_ENDED, "{}", NOW);
            stores.events().append(event);
            stores.events().append(event);
            assertThat(stores.events().listAfter("s_worker_roles", 0, 10)).hasSize(1);

            SessionEvent later = new SessionEvent(0, "evt_contract_2", stores.tenantId(),
                    principal.principalId(), "t_roles", "s_worker_roles",
                    SessionEventType.TURN_ENDED,
                    "{\"lastAssistantMessage\":\"完成\"}", NOW.plusSeconds(1));
            stores.events().append(later);
            // jsonb 会规范化空白，内存实现保留原文；只断言字段与值。
            assertThat(stores.events().latestOfType(
                    "s_worker_roles", SessionEventType.TURN_ENDED))
                    .get()
                    .extracting(SessionEvent::payload)
                    .asString()
                    .contains("\"lastAssistantMessage\"", "完成");
            assertThat(stores.events().latestOfType(
                    "s_worker_roles", SessionEventType.TASK_UPDATED)).isEmpty();

            SessionEvent stored = stores.events().findByEventId("evt_contract")
                    .orElseThrow();
            assertThat(stored.seq()).isPositive();
            assertThat(stored.type()).isEqualTo(SessionEventType.TURN_ENDED);
            assertThat(stores.events().latestSeq("s_worker_roles"))
                    .isEqualTo(stores.events().findByEventId("evt_contract_2")
                            .orElseThrow().seq());
            SessionEvent batched = new SessionEvent(0, "evt_contract_3", stores.tenantId(),
                    principal.principalId(), "t_roles", "s_worker_roles",
                    SessionEventType.TASK_UPDATED, "{}", NOW.plusSeconds(2));
            stores.events().appendAll(List.of(event, batched));
            assertThat(stores.events().findByEventId("evt_contract_3")).isPresent();
            assertThat(stores.events().latestSeq("s_worker_roles"))
                    .isEqualTo(stores.events().findByEventId("evt_contract_3")
                            .orElseThrow().seq());
            assertThat(stores.events().listAfter("s_worker_roles", 0, 10)).hasSize(3);
            assertThat(stores.events().latestSeq("s_unknown_session")).isZero();
        }
    }

    @Test
    void assignmentLedgerRoundTripAndIdempotency() {
        try (var stores = fixture()) {
            stores.tenants().ensure(tenant(stores));
            Principal principal = stores.principals().saveHumanWithIdentity(
                    principal(stores, "p_assignment"),
                    identity(stores, "p_assignment", "cli", "acct_assignment"));
            Workspace workspace = workspace(stores, "ws_assignment", principal.principalId());
            stores.workspaces().save(workspace);
            stores.agents().save(agent(stores, "main@" + principal.principalId(),
                    principal.principalId()));
            stores.tasks().create(task(stores, principal, workspace, "t_assignment"));
            SessionScope scope = new SessionScope(stores.tenantId(), principal.principalId(),
                    "ws_assignment", "main@" + principal.principalId());
            stores.sessions().adoptRoot(new Session("s_main_asg", scope, SessionStatus.ACTIVE,
                    NOW, SessionRole.MAIN, null, null, null));
            stores.sessions().adoptWorker(new Session("s_worker_asg", scope, SessionStatus.ACTIVE,
                    NOW, SessionRole.WORKER, "t_assignment", "s_main_asg", "worker"));

            Assignment first = new Assignment("asg_1", stores.tenantId(),
                    principal.principalId(), "ws_assignment", "server", "s_main_asg",
                    "s_worker_asg", "req_1", AssignmentMode.CONTINUE, "调研", "msg_1",
                    NOW, null, null, null);
            assertThat(stores.assignments().createIfAbsent(first)).isEqualTo(first);
            Assignment duplicate = new Assignment("asg_other", stores.tenantId(),
                    principal.principalId(), "ws_assignment", "server", "s_main_asg",
                    "s_worker_asg", "req_1", AssignmentMode.CONTINUE, "调研", "msg_1",
                    NOW, null, null, null);
            assertThat(stores.assignments().createIfAbsent(duplicate).assignmentId())
                    .isEqualTo("asg_1");
            assertThat(stores.assignments().findByRequestId(
                    stores.tenantId(), principal.principalId(), "req_1")).contains(first);
            assertThat(stores.assignments().listByDispatcher(
                    stores.tenantId(), principal.principalId(), "s_main_asg", 10))
                    .containsExactly(first);
            assertThat(stores.assignments().listByTarget(
                    stores.tenantId(), principal.principalId(), "s_worker_asg", 10))
                    .containsExactly(first);
            assertThat(stores.assignments().listByTask(
                    stores.tenantId(), principal.principalId(), "t_assignment", 10))
                    .containsExactly(first);

            AssignmentDelivery delivery = new AssignmentDelivery("del_1", "asg_1", "server",
                    1, "lease_1", null, null, null, null, null, null);
            assertThat(stores.assignments().createDeliveryIfAbsent(delivery)).isEqualTo(delivery);
            assertThat(stores.assignments().createDeliveryIfAbsent(new AssignmentDelivery(
                    "del_other", "asg_1", "server", 1, null, null, null, null, null, null, null))
                    .deliveryId()).isEqualTo("del_1");
            AssignmentDelivery dispatched = delivery.dispatch(NOW, NOW.plusSeconds(60));
            stores.assignments().updateDelivery(dispatched);
            assertThat(stores.assignments().findDelivery("asg_1", 1)).contains(dispatched);

            AssignmentReport report = new AssignmentReport("rp_1", "asg_1",
                    AssignmentReportKind.READY, "完成", "[]", NOW.plusSeconds(5),
                    "s_worker_asg", "1", "msg_report_1");
            assertThat(stores.assignments().appendReport(report)).isEqualTo(report);
            assertThat(stores.assignments().appendReport(new AssignmentReport("rp_other",
                    "asg_1", AssignmentReportKind.READY, "重复", "[]", NOW.plusSeconds(6),
                    "s_worker_asg", "1", "msg_report_1")).reportId()).isEqualTo("rp_1");
            assertThat(stores.assignments().listReports("asg_1")).containsExactly(report);
            assertThat(stores.assignments().latestReport("asg_1")).contains(report);

            for (AssignmentReportKind kind : List.of(
                    AssignmentReportKind.PROGRESS, AssignmentReportKind.WAITING,
                    AssignmentReportKind.BLOCKED, AssignmentReportKind.FAILED,
                    AssignmentReportKind.DROPPED)) {
                assertThat(stores.assignments().appendReport(new AssignmentReport(
                        "rp_" + kind.dbValue(), "asg_1", kind, "摘要", "[]",
                        NOW.plusSeconds(7), "s_worker_asg", "1",
                        "msg_report_" + kind.dbValue()))).extracting(AssignmentReport::kind)
                        .isEqualTo(kind);
            }
            assertThat(stores.assignments().listReports("asg_1"))
                    .extracting(AssignmentReport::kind)
                    .containsExactlyInAnyOrder(AssignmentReportKind.values());

            Assignment cancelled = first.requestCancel(NOW.plusSeconds(10))
                    .cancel(NOW.plusSeconds(11), "stopped");
            stores.assignments().updateCancel(cancelled);
            assertThat(stores.assignments().find("asg_1")).contains(cancelled);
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

    private static Task task(StoreFixture stores, Principal principal,
                             Workspace workspace, String id) {
        return new Task(id, stores.tenantId(), principal.principalId(), workspace.workspaceId(),
                "Contract task", "goal", null,
                "tasks/" + id, NOW, NOW, null);
    }

    private static AttentionItem attention(StoreFixture stores, Principal principal,
                                           String id, String dedupeKey) {
        return new AttentionItem(id, stores.tenantId(), principal.principalId(),
                null, null, "moss.approval", "APPROVAL", AttentionState.OPEN,
                "Contract attention", "body", "null", "[]", true, dedupeKey, null,
                NOW, NOW, null, null);
    }

    private static ResultPack result(StoreFixture stores, Principal principal,
                                     String id, String sessionId, String summary) {
        return new ResultPack(id, stores.tenantId(), principal.principalId(),
                "t_result", sessionId, summary, "[]", "[]", "[]", "[]", NOW);
    }
}
