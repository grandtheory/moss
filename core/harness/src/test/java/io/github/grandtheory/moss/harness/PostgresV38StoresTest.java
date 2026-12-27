package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcConfirmationStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcMainWakeupStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodeBindingStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodePairingStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodePreferenceStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNodeStore;
import io.github.grandtheory.moss.application.NodePolicy;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.domain.MainWakeup;
import io.github.grandtheory.moss.domain.MainWakeupStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.NodeConnectionHub;
import io.github.grandtheory.moss.harness.UuidIdGenerator;

/** v38 新增 PG store 的 SQL 冒烟；完整契约仍由既有 StoreContractTest 覆盖旧 store。 */
class PostgresV38StoresTest extends PostgresTestSupport {

    @Test
    void v38StoreQueriesExecuteOnPostgres() {
        try (var database = open()) {
            var connections = database.connections();
            assertThat(new JdbcConfirmationStore(connections)
                    .listByMainSession("t_test", "p_test", "s_test", 10)).isEmpty();
            assertThat(new JdbcNodePairingStore(connections)
                    .listByPrincipal("t_test", "p_test")).isEmpty();
            assertThat(new JdbcMainWakeupStore(connections)
                    .listByMainSession("t_test", "p_test", "s_test", 10)).isEmpty();
            assertThat(new JdbcNodeStore(connections).find("nd_missing")).isEmpty();
            assertThat(new JdbcNodeBindingStore(connections)
                    .findByNodeId("nd_missing")).isEmpty();
            assertThat(new JdbcNodePreferenceStore(connections)
                    .find("t_test", "p_test")).isEmpty();
        }
    }

    @Test
    void mainWakeupCreateIfAbsentConflictAndListMapping() {
        try (var database = open()) {
            var connections = database.connections();
            connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO tenants (tenant_id, name, status)
                        VALUES ('t_v38', 'v38', 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO principals
                            (principal_id, tenant_id, kind, display_name, os_uid, status)
                        VALUES ('p_v38', 't_v38', 'HUMAN', 'v38', 38001, 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO workspaces
                            (workspace_id, tenant_id, principal_id, relative_path, status)
                        VALUES ('ws_v38', 't_v38', 'p_v38', 'principals/p_v38', 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO agents
                            (agent_id, tenant_id, principal_id, kind, display_name, status)
                        VALUES ('a_v38', 't_v38', 'p_v38', 'MAIN', 'Main', 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO sessions
                            (session_id, tenant_id, principal_id, workspace_id, agent_id,
                             status, last_active_at)
                        VALUES ('s_v38', 't_v38', 'p_v38', 'ws_v38', 'a_v38',
                                'ACTIVE', now())
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO assignments
                            (assignment_id, tenant_id, principal_id, workspace_id,
                             dispatcher_session_id, target_session_id, request_id, mode)
                        VALUES ('as_v38', 't_v38', 'p_v38', 'ws_v38',
                                's_v38', 's_v38', 'req_v38', 'continue')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO assignment_reports
                            (report_id, assignment_id, kind, summary, source_session_id, message_id)
                        VALUES ('rep_v38', 'as_v38', 'ready', 'done', 's_v38', 'msg_v38')
                        """)) {
                    statement.executeUpdate();
                }
                return null;
            });

            var store = new JdbcMainWakeupStore(connections);
            Instant createdAt = Instant.parse("2026-12-25T00:00:00Z");
            MainWakeup first = store.createIfAbsent(new MainWakeup(
                    "wk_v38", "t_v38", "p_v38", "s_v38", "as_v38", "rep_v38",
                    MainWakeupStatus.PENDING, 0, null, null, null, null, createdAt, null));
            assertThat(first.wakeupId()).isEqualTo("wk_v38");

            MainWakeup existing = store.createIfAbsent(new MainWakeup(
                    "wk_v38_dup", "t_v38", "p_v38", "s_v38", "as_v38", "rep_v38",
                    MainWakeupStatus.PENDING, 0, null, null, null, null,
                    createdAt.plusSeconds(1), null));
            assertThat(existing.wakeupId()).isEqualTo("wk_v38");
            assertThat(existing.assignmentId()).isEqualTo("as_v38");
            assertThat(existing.reportId()).isEqualTo("rep_v38");
            assertThat(existing.status()).isEqualTo(MainWakeupStatus.PENDING);
            assertThat(existing.createdAt()).isEqualTo(createdAt);

            var listed = store.listByMainSession("t_v38", "p_v38", "s_v38", 10);
            assertThat(listed).hasSize(1);
            assertThat(listed.getFirst().wakeupId()).isEqualTo("wk_v38");
            assertThat(listed.getFirst().assignmentId()).isEqualTo("as_v38");
            assertThat(listed.getFirst().createdAt()).isEqualTo(createdAt);
        }
    }

    @Test
    void pairingClaimsCodeBeforeNodeRowAndLinksNodeAfterCreateOnPostgres() {
        try (var database = open()) {
            var connections = database.connections();
            connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO tenants (tenant_id, name, status)
                        VALUES ('t_v38p', 'v38p', 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO principals
                            (principal_id, tenant_id, kind, display_name, os_uid, status)
                        VALUES ('p_v38p', 't_v38p', 'HUMAN', 'v38p', 38002, 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                try (var statement = connection.prepareStatement("""
                        INSERT INTO workspaces
                            (workspace_id, tenant_id, principal_id, relative_path, status)
                        VALUES ('ws_v38p', 't_v38p', 'p_v38p',
                                'tenants/t_v38p/principals/p_v38p', 'ACTIVE')
                        """)) {
                    statement.executeUpdate();
                }
                return null;
            });

            var pairings = new JdbcNodePairingStore(connections);
            var registry = new NodeRegistryService(
                    new JdbcNodeStore(connections),
                    new JdbcNodeBindingStore(connections),
                    pairings,
                    new NodeConnectionHub(),
                    (Clock) Instant::now,
                    new UuidIdGenerator(),
                    NodePolicy.defaults());
            Principal principal = new Principal("p_v38p", "t_v38p", PrincipalKind.HUMAN,
                    null, "v38p", 38002, PrincipalStatus.ACTIVE);
            Workspace workspace = new Workspace("ws_v38p", "t_v38p", "p_v38p",
                    Workspace.relativePathFor("t_v38p", "p_v38p"), WorkspaceStatus.ACTIVE);

            var created = registry.createPairingCode(principal, workspace);
            var ack = registry.authenticate(new NodeRegistryService.HelloRequest(
                    "moss.node.v1", created.code(), null, null, "我的 Mac",
                    "0.1.0", "0.2.3-alpha.3", "/Users/me/Moss", "{\"maxSlots\":1}", 0L));

            assertThat(ack.nodeId()).startsWith("nd");
            var stored = pairings.listByPrincipal("t_v38p", "p_v38p").getFirst();
            assertThat(stored.usedAt()).isNotNull();
            assertThat(stored.usedNodeId()).isEqualTo(ack.nodeId());
            assertThat(registry.listNodes("t_v38p", "p_v38p"))
                    .anyMatch(view -> view.nodeId().equals(ack.nodeId())
                            && view.name().equals("我的 Mac"));
        }
    }
}
