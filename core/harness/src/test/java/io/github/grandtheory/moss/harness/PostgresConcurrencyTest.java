package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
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

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcAgentCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcPrincipalStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionEventStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcUidAllocator;
import io.github.grandtheory.moss.adapter.postgres.JdbcWorkspaceStore;
import io.github.grandtheory.moss.application.AgentCatalogService;
import io.github.grandtheory.moss.application.IdentityAlreadyBoundException;
import io.github.grandtheory.moss.application.PrincipalService;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.WorkspaceService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;

/** A3/A10：并发首次进入只留一套；身份冲突拒绝、同 Principal 幂等。 */
class PostgresConcurrencyTest extends PostgresTestSupport {

    @Test
    void concurrentFirstEntryCreatesOneOwnershipChain() throws Exception {
        try (var database = open()) {
            var connections = database.connections();
            var tenants = new JdbcTenantStore(connections);
            var principals = new JdbcPrincipalStore(connections);
            var workspaces = new JdbcWorkspaceStore(connections);
            var agents = new JdbcAgentCatalog(connections);
            var sessions = new JdbcSessionStore(connections);
            var uids = new JdbcUidAllocator(connections);
            tenants.ensure(new Tenant("t_race", "Race", TenantStatus.ACTIVE));

            PrincipalService principalService = new PrincipalService(
                    principals, new io.github.grandtheory.moss.harness.UuidIdGenerator(), uids);
            TenancyService tenancy = new TenancyService(
                    tenants, principalService,
                    new WorkspaceService(workspaces),
                    new AgentCatalogService(agents),
                    new SessionService(sessions,
                            new io.github.grandtheory.moss.harness.UuidIdGenerator(), Clock.system()),
                    database.transactions());

            int threads = 16;
            CyclicBarrier barrier = new CyclicBarrier(threads);
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            Set<String> principalIds = new HashSet<>();
            Set<String> workspaceIds = new HashSet<>();
            Set<String> agentIds = new HashSet<>();
            Set<String> sessionIds = new HashSet<>();
            try {
                List<Future<TenancyContext>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(pool.submit(() -> {
                        barrier.await(10, TimeUnit.SECONDS);
                        return tenancy.enter("t_race", "cli", "acct_race", "Race");
                    }));
                }
                for (Future<TenancyContext> future : futures) {
                    TenancyContext context = future.get(20, TimeUnit.SECONDS);
                    principalIds.add(context.principal().principalId());
                    workspaceIds.add(context.workspace().workspaceId());
                    agentIds.add(context.agent().agentId());
                    sessionIds.add(context.session().sessionId());
                }
            } finally {
                pool.shutdownNow();
            }

            assertThat(principalIds).hasSize(1);
            assertThat(workspaceIds).hasSize(1);
            assertThat(agentIds).hasSize(1);
            assertThat(sessionIds).hasSize(1);
            assertThat(count(connections, "principals", "t_race")).isEqualTo(1);
            assertThat(count(connections, "principal_identities", "t_race")).isEqualTo(1);
            assertThat(count(connections, "workspaces", "t_race")).isEqualTo(1);
            assertThat(count(connections, "agents", "t_race")).isEqualTo(1);
            assertThat(countOpenSessions(connections, "t_race")).isEqualTo(1);
        }
    }

    @Test
    void samePrincipalEntersThroughTwoProviders() {
        try (var database = open()) {
            var connections = database.connections();
            var tenants = new JdbcTenantStore(connections);
            var principals = new JdbcPrincipalStore(connections);
            var workspaces = new JdbcWorkspaceStore(connections);
            var agents = new JdbcAgentCatalog(connections);
            var sessions = new JdbcSessionStore(connections);
            tenants.ensure(new Tenant("t_cross", "Cross", TenantStatus.ACTIVE));

            PrincipalService principalService = new PrincipalService(
                    principals, new UuidIdGenerator(), new JdbcUidAllocator(connections));
            TenancyService tenancy = new TenancyService(
                    tenants, principalService,
                    new WorkspaceService(workspaces),
                    new AgentCatalogService(agents),
                    new SessionService(sessions, new UuidIdGenerator(), Clock.system()),
                    database.transactions());

            TenancyContext cli = tenancy.enter("t_cross", "cli", "acct_cross", "Cross");
            principals.bindIdentity(new PrincipalIdentity(
                    "t_cross", cli.principal().principalId(), "feishu", "on_cross"));
            TenancyContext feishu = tenancy.enter("t_cross", "feishu", "on_cross", "Cross");

            assertThat(feishu.principal().principalId())
                    .isEqualTo(cli.principal().principalId());
            assertThat(feishu.workspace().workspaceId())
                    .isEqualTo(cli.workspace().workspaceId());
            assertThat(feishu.agent().agentId()).isEqualTo(cli.agent().agentId());
            assertThat(feishu.session().sessionId()).isEqualTo(cli.session().sessionId());
            assertThat(count(connections, "principals", "t_cross")).isEqualTo(1);
            assertThat(count(connections, "workspaces", "t_cross")).isEqualTo(1);
            assertThat(count(connections, "agents", "t_cross")).isEqualTo(1);
            assertThat(countOpenSessions(connections, "t_cross")).isEqualTo(1);
        }
    }

    @Test
    void identityConflictIsRejectedAndSamePrincipalIsIdempotent() {
        try (var database = open()) {
            var connections = database.connections();
            var tenants = new JdbcTenantStore(connections);
            var principals = new JdbcPrincipalStore(connections);
            var uids = new JdbcUidAllocator(connections);
            tenants.ensure(new Tenant("t_identity", "Identity", TenantStatus.ACTIVE));

            Principal alice = principals.saveHumanWithIdentity(
                    new Principal("p_alice", "t_identity", PrincipalKind.HUMAN, null, "Alice",
                            uids.allocate(), PrincipalStatus.ACTIVE),
                    new PrincipalIdentity("t_identity", "p_alice", "feishu", "on_shared"));
            principals.saveHumanWithIdentity(
                    new Principal("p_bob", "t_identity", PrincipalKind.HUMAN, null, "Bob",
                            uids.allocate(), PrincipalStatus.ACTIVE),
                    new PrincipalIdentity("t_identity", "p_bob", "cli", "acct_bob"));

            assertThatThrownBy(() -> principals.bindIdentity(
                    new PrincipalIdentity("t_identity", "p_bob", "feishu", "on_shared")))
                    .isInstanceOf(IdentityAlreadyBoundException.class);
            assertThat(principals.findByIdentity("t_identity", "feishu", "on_shared"))
                    .contains(alice);

            principals.bindIdentity(
                    new PrincipalIdentity("t_identity", "p_alice", "feishu", "on_shared"));
            assertThat(principals.listIdentities("t_identity", "p_alice")).hasSize(1);
        }
    }

    @Test
    void sessionEventAppendWaitsForSameSessionAdvisoryTransactionLock() throws Exception {
        try (var database = open()) {
            var store = new JdbcSessionEventStore(database.connections());
            String sessionId = "s_adv_lock";
            SessionEvent event = new SessionEvent(0, "evt_adv_lock", "t_adv_lock",
                    "p_adv_lock", null, sessionId, SessionEventType.TURN_ENDED,
                    "{}", Instant.now());
            ExecutorService pool = Executors.newSingleThreadExecutor();
            try (Connection holder = database.dataSource().getConnection()) {
                holder.setAutoCommit(false);
                try (var lock = holder.prepareStatement(
                        "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                    lock.setString(1, sessionId);
                    lock.execute();
                }
                long startedAt = System.nanoTime();
                Future<?> append = pool.submit(() -> store.append(event));
                Thread.sleep(250);
                assertThat(append.isDone())
                        .as("append must block while another transaction holds same-session lock")
                        .isFalse();
                holder.commit();
                append.get(5, TimeUnit.SECONDS);
                long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
                assertThat(elapsedMs).isGreaterThanOrEqualTo(200);
            } finally {
                pool.shutdownNow();
            }
            assertThat(store.listAfter(sessionId, 0, 10))
                    .extracting(SessionEvent::eventId)
                    .containsExactly("evt_adv_lock");
        }
    }

    private static int count(
            io.github.grandtheory.moss.adapter.postgres.JdbcConnections connections,
            String table, String tenantId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT count(*) FROM " + table + " WHERE tenant_id = ?")) {
                statement.setString(1, tenantId);
                var rows = statement.executeQuery();
                rows.next();
                return rows.getInt(1);
            }
        });
    }

    private static int countOpenSessions(
            io.github.grandtheory.moss.adapter.postgres.JdbcConnections connections,
            String tenantId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT count(*) FROM sessions WHERE tenant_id = ? AND status <> 'ENDED'")) {
                statement.setString(1, tenantId);
                var rows = statement.executeQuery();
                rows.next();
                return rows.getInt(1);
            }
        });
    }
}
