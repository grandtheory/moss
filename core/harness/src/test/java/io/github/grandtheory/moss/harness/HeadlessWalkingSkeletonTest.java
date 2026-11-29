package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.AgentCatalogService;
import io.github.grandtheory.moss.application.PrincipalService;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.TurnService;
import io.github.grandtheory.moss.application.WorkspaceService;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntime;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntimeFactory;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.memory.ImmediateTransactions;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;
import io.github.grandtheory.moss.harness.support.SequentialUidAllocator;

/**
 * 无渠道、无数据库、无 DSH 的走通测试：账号进入后拿到完整归属链，
 * 一轮请求落到 Runtime 并回来，且两个 Principal 之间互不共享。
 */
class HeadlessWalkingSkeletonTest {

    private static final String TENANT = "t_default";

    private final InMemoryTenantStore tenants =
            new InMemoryTenantStore(new Tenant(TENANT, "Default", TenantStatus.ACTIVE));
    private final InMemoryPrincipalStore principalStore = new InMemoryPrincipalStore();
    private final InMemoryWorkspaceStore workspaceStore = new InMemoryWorkspaceStore();
    private final InMemoryAgentCatalog agentStore = new InMemoryAgentCatalog();
    private final InMemorySessionStore sessionStore = new InMemorySessionStore();
    private final SequentialIdGenerator ids = new SequentialIdGenerator();
    private final SequentialUidAllocator uids = new SequentialUidAllocator(30000);
    private final FixedClock clock = new FixedClock(Instant.parse("2026-11-29T08:00:00Z"));
    private final FakeKernelRuntimeFactory runtimeFactory = new FakeKernelRuntimeFactory();
    private final SessionKernelRegistry registry = new SessionKernelRegistry(runtimeFactory);

    private final PrincipalService principals = new PrincipalService(principalStore, ids, uids);
    private final WorkspaceService workspaces = new WorkspaceService(workspaceStore);
    private final AgentCatalogService agents = new AgentCatalogService(agentStore);
    private final SessionService sessions = new SessionService(sessionStore, ids, clock);
    private final TenancyService tenancy = new TenancyService(
            tenants, principals, workspaces, agents, sessions, new ImmediateTransactions());
    private final TurnService turns = new TurnService(registry, ids, Duration.ofSeconds(5));

    @AfterEach
    void closeRegistry() {
        registry.close();
    }

    @Test
    void accountGetsFullOwnershipChain() {
        TenancyContext context = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");

        assertThat(context.tenant().tenantId()).isEqualTo(TENANT);
        assertThat(context.principal().kind()).isEqualTo(PrincipalKind.HUMAN);
        assertThat(principalStore.findByIdentity(TENANT, "cli", "acct_alice"))
                .contains(context.principal());
        assertThat(context.principal().osUid()).isEqualTo(30000);
        assertThat(context.workspace().relativePath())
                .isEqualTo("tenants/t_default/principals/" + context.principal().principalId());
        assertThat(context.agent().agentId())
                .isEqualTo("main@" + context.principal().principalId());
        assertThat(context.session().scope()).isEqualTo(new SessionScope(
                TENANT,
                context.principal().principalId(),
                context.workspace().workspaceId(),
                context.agent().agentId()));
    }

    @Test
    void secondEntryReusesPrincipalWorkspaceAgentAndSession() {
        TenancyContext first = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        TenancyContext second = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");

        assertThat(second.principal().principalId()).isEqualTo(first.principal().principalId());
        assertThat(second.workspace().workspaceId()).isEqualTo(first.workspace().workspaceId());
        assertThat(second.agent().agentId()).isEqualTo(first.agent().agentId());
        assertThat(second.session().sessionId()).isEqualTo(first.session().sessionId());
        assertThat(principalStore.listByTenant(TENANT)).hasSize(1);
    }

    @Test
    void samePrincipalResolvesThroughTwoProviders() {
        TenancyContext cli = tenancy.enter(TENANT, "cli", "acct_multi", "Multi");
        principalStore.bindIdentity(new PrincipalIdentity(
                TENANT, cli.principal().principalId(), "feishu", "on_multi"));

        TenancyContext feishu = tenancy.enter(TENANT, "feishu", "on_multi", "Multi");

        assertThat(feishu.principal().principalId()).isEqualTo(cli.principal().principalId());
        assertThat(feishu.workspace().workspaceId()).isEqualTo(cli.workspace().workspaceId());
        assertThat(feishu.agent().agentId()).isEqualTo(cli.agent().agentId());
        assertThat(feishu.session().sessionId()).isEqualTo(cli.session().sessionId());
        assertThat(principalStore.listByTenant(TENANT)).hasSize(1);
    }

    @Test
    void twoPrincipalsNeverShareWorkspaceAgentOrSession() {
        TenancyContext alice = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        TenancyContext bob = tenancy.enter(TENANT, "cli", "acct_bob", "Bob");

        assertThat(alice.principal().principalId()).isNotEqualTo(bob.principal().principalId());
        assertThat(alice.workspace().workspaceId()).isNotEqualTo(bob.workspace().workspaceId());
        assertThat(alice.workspace().relativePath()).isNotEqualTo(bob.workspace().relativePath());
        assertThat(alice.agent().agentId()).isNotEqualTo(bob.agent().agentId());
        assertThat(alice.session().sessionId()).isNotEqualTo(bob.session().sessionId());
        assertThat(alice.principal().osUid()).isNotEqualTo(bob.principal().osUid());
    }

    @Test
    void concurrentFirstEntryYieldsOnePrincipalAndOneWorkspace() throws Exception {
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            CyclicBarrier barrier = new CyclicBarrier(threads);
            List<Future<TenancyContext>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return tenancy.enter(TENANT, "cli", "acct_race", "Race");
                }));
            }

            Set<String> principalIds = new HashSet<>();
            Set<String> workspaceIds = new HashSet<>();
            for (Future<TenancyContext> future : futures) {
                TenancyContext context = future.get(5, TimeUnit.SECONDS);
                principalIds.add(context.principal().principalId());
                workspaceIds.add(context.workspace().workspaceId());
            }

            assertThat(principalIds).hasSize(1);
            assertThat(workspaceIds).hasSize(1);
            assertThat(principalStore.listByTenant(TENANT)).hasSize(1);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void turnRunsThroughRuntimeAndReturnsResult() {
        TenancyContext context = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");

        TurnResult result = turns.run(context, "你好");

        assertThat(result.succeeded()).isTrue();
        assertThat(result.finalText()).isEqualTo("echo:你好");
        assertThat(runtimeFactory.started()).hasSize(1);
        FakeKernelRuntime runtime = runtimeFactory.lastStarted();
        assertThat(runtime.sessionId()).isEqualTo(context.session().sessionId());
        assertThat(runtime.prompts()).singleElement().satisfies(prompt -> {
            assertThat(prompt.sessionId()).isEqualTo(context.session().sessionId());
            assertThat(prompt.agentId()).isEqualTo(context.agent().agentId());
            assertThat(prompt.text()).isEqualTo("你好");
        });
    }

    @Test
    void sameSessionReusesOneRuntime() {
        TenancyContext first = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        turns.run(first, "first");

        TenancyContext second = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        turns.run(second, "second");

        assertThat(runtimeFactory.started()).hasSize(1);
        assertThat(runtimeFactory.lastStarted().prompts()).hasSize(2);
    }

    @Test
    void differentPrincipalsGetDifferentRuntimes() {
        turns.run(tenancy.enter(TENANT, "cli", "acct_alice", "Alice"), "hi");
        turns.run(tenancy.enter(TENANT, "cli", "acct_bob", "Bob"), "hi");

        assertThat(runtimeFactory.started()).hasSize(2);
        assertThat(runtimeFactory.started().get(0).sessionId())
                .isNotEqualTo(runtimeFactory.started().get(1).sessionId());
    }

    @Test
    void forgedContextIsRejectedBeforeRuntimeStarts() {
        TenancyContext alice = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        TenancyContext bob = tenancy.enter(TENANT, "cli", "acct_bob", "Bob");
        // Alice 的会话被拼进 Bob 的上下文：典型的越权构造。
        TenancyContext forged = new TenancyContext(
                alice.tenant(), bob.principal(), bob.workspace(), bob.agent(), alice.session());

        assertThatThrownBy(() -> turns.run(forged, "steal"))
                .isInstanceOf(TenancyAccessException.class);
        assertThat(runtimeFactory.started()).isEmpty();
    }

    @Test
    void suspendedTenantIsRejected() {
        tenants.put(new Tenant(TENANT, "Default", TenantStatus.SUSPENDED));

        assertThatThrownBy(() -> tenancy.enter(TENANT, "cli", "acct_alice", "Alice"))
                .isInstanceOf(TenancyAccessException.class);
    }

    @Test
    void unknownTenantIsRejected() {
        assertThatThrownBy(() -> tenancy.enter("t_missing", "cli", "acct_alice", "Alice"))
                .isInstanceOf(TenancyAccessException.class);
    }

    @Test
    void disabledPrincipalCannotReenter() {
        TenancyContext context = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        Principal principal = context.principal();
        principalStore.save(new Principal(
                principal.principalId(), principal.tenantId(), principal.kind(),
                principal.ownerPrincipalId(), principal.displayName(),
                principal.osUid(), PrincipalStatus.DISABLED));

        assertThatThrownBy(() -> tenancy.enterAs(TENANT, principal.principalId()))
                .isInstanceOf(TenancyAccessException.class);
    }

    @Test
    void agentPrincipalGetsItsOwnWorkspaceAndMainAgent() {
        TenancyContext owner = tenancy.enter(TENANT, "cli", "acct_alice", "Alice");
        Principal agentPrincipal =
                principals.createAgent(TENANT, owner.principal().principalId(), "Researcher");

        TenancyContext agent = tenancy.enterAs(TENANT, agentPrincipal.principalId());

        assertThat(agent.principal().kind()).isEqualTo(PrincipalKind.AGENT);
        assertThat(agent.principal().ownerPrincipalId())
                .isEqualTo(owner.principal().principalId());
        assertThat(agent.workspace().workspaceId())
                .isNotEqualTo(owner.workspace().workspaceId());
        assertThat(agent.agent().agentId())
                .isEqualTo("main@" + agentPrincipal.principalId());
        Agent firstAgent = agent.agent();
        assertThat(firstAgent.principalId()).isEqualTo(agentPrincipal.principalId());
    }
}
