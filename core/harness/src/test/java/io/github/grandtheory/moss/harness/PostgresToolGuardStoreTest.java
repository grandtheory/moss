package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcToolGuardStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcToolPermissionStore;
import io.github.grandtheory.moss.adapter.postgres.PersistenceException;
import io.github.grandtheory.moss.adapter.postgres.PostgresDatabase;
import io.github.grandtheory.moss.application.toolguard.ApprovalState;
import io.github.grandtheory.moss.application.toolguard.ResourceKind;
import io.github.grandtheory.moss.application.toolguard.ResourceRef;
import io.github.grandtheory.moss.application.toolguard.ToolActor;
import io.github.grandtheory.moss.application.toolguard.ToolApproval;
import io.github.grandtheory.moss.application.toolguard.ToolApprovalDraft;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorizationDraft;
import io.github.grandtheory.moss.application.toolguard.ToolDecision;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.application.toolguard.ToolScope;

/** A6/A7：PG 的授权/审批/派发事实与 Principal 授权读取。 */
class PostgresToolGuardStoreTest extends PostgresTestSupport {

    private static final Instant NOW = Instant.parse("2026-12-02T00:00:00Z");
    private static final ToolActor ACTOR =
            new ToolActor("t_guard_record", "p_a", "ws_a", "main@p_a");

    @Test
    void recordsAuthorizationAndApprovalAtomically() {
        try (PostgresDatabase database = open()) {
            seed(database, ACTOR.tenantId(), ACTOR.principalId(), 51001);
            JdbcToolGuardStore store = new JdbcToolGuardStore(database.connections());

            ToolAuthorizationDraft draft = new ToolAuthorizationDraft(
                    "ta_1", ACTOR, "s_1", "turn_1", "call_1", "cross.session.read",
                    ToolScope.CROSS_PRINCIPAL, ToolRisk.INTERNAL, null, "sha256:abc",
                    new ResourceRef("p_b", ResourceKind.SESSION, "s_b"),
                    ToolDecision.Outcome.ASK, null, "ap_1", NOW);
            ToolApprovalDraft approval = new ToolApprovalDraft(
                    "ap_1", "ta_1", "p_a", "p_b", "p_b", NOW.plusSeconds(300), NOW);

            store.record(draft, approval);

            assertThat(store.find("ta_1")).get().satisfies(saved -> {
                assertThat(saved.turnId()).isEqualTo("turn_1");
                assertThat(saved.decision()).isEqualTo(ToolDecision.Outcome.ASK);
                assertThat(saved.resource()).isEqualTo(
                        new ResourceRef("p_b", ResourceKind.SESSION, "s_b"));
            });
            assertThat(store.findByToolCall("turn_1", "call_1")).isPresent();
            assertThat(store.findApproval("ap_1")).get()
                    .extracting(ToolApproval::state)
                    .isEqualTo(ApprovalState.PENDING);

            assertThatThrownBy(() -> store.record(draft, approval))
                    .isInstanceOf(PersistenceException.class);
        }
    }

    @Test
    void decisionDispatchAndConsumptionAreSingleUse() {
        try (PostgresDatabase database = open()) {
            seed(database, ACTOR.tenantId(), ACTOR.principalId(), 51002);
            JdbcToolGuardStore store = new JdbcToolGuardStore(database.connections());
            store.record(new ToolAuthorizationDraft(
                            "ta_2", ACTOR, "s_1", "turn_2", "call_2", "cross.session.read",
                            ToolScope.CROSS_PRINCIPAL, ToolRisk.INTERNAL, null, null,
                            new ResourceRef("p_b", ResourceKind.SESSION, "s_b"),
                            ToolDecision.Outcome.ASK, null, "ap_2", NOW),
                    new ToolApprovalDraft("ap_2", "ta_2", "p_a", "p_b", "p_b",
                            NOW.plusSeconds(300), NOW));

            assertThat(store.decideApproval("ap_2", "p_b", true, NOW).state())
                    .isEqualTo(ApprovalState.APPROVED);
            store.markDispatched("ta_2", NOW);

            assertThat(store.isDispatched("ta_2")).isTrue();
            assertThat(store.findApproval("ap_2")).get()
                    .extracting(ToolApproval::consumedAt)
                    .isEqualTo(NOW);
            assertThatThrownBy(() -> store.markDispatched("ta_2", NOW))
                    .isInstanceOf(PersistenceException.class);
        }
    }

    @Test
    void expiredApprovalCannotBeDecided() {
        try (PostgresDatabase database = open()) {
            seed(database, ACTOR.tenantId(), ACTOR.principalId(), 51003);
            JdbcToolGuardStore store = new JdbcToolGuardStore(database.connections());
            store.record(new ToolAuthorizationDraft(
                            "ta_3", ACTOR, "s_1", "turn_3", "call_3", "external.mail",
                            ToolScope.EXTERNAL, ToolRisk.EXTERNAL, null, null, null,
                            ToolDecision.Outcome.ASK, null, "ap_3", NOW),
                    new ToolApprovalDraft("ap_3", "ta_3", "p_a", null, "p_admin",
                            NOW.plusSeconds(300), NOW));

            assertThat(store.expireApproval("ap_3", NOW).state())
                    .isEqualTo(ApprovalState.PENDING);
            assertThat(store.expireApproval("ap_3", NOW.plusSeconds(300)).state())
                    .isEqualTo(ApprovalState.EXPIRED);
            assertThatThrownBy(() ->
                    store.decideApproval("ap_3", "p_admin", true, NOW.plusSeconds(301)))
                    .isInstanceOf(IllegalStateException.class);
        }
    }

    @Test
    void lateDecisionPersistsExpiryInsteadOfRollingItBack() {
        try (PostgresDatabase database = open()) {
            seed(database, ACTOR.tenantId(), ACTOR.principalId(), 51005);
            JdbcToolGuardStore store = new JdbcToolGuardStore(database.connections());
            Instant expiresAt = NOW.plusSeconds(300);
            store.record(new ToolAuthorizationDraft(
                            "ta_4", ACTOR, "s_1", "turn_4", "call_4", "external.mail",
                            ToolScope.EXTERNAL, ToolRisk.EXTERNAL, null, null, null,
                            ToolDecision.Outcome.ASK, null, "ap_4", NOW),
                    new ToolApprovalDraft("ap_4", "ta_4", "p_a", null, "p_admin",
                            expiresAt, NOW));

            assertThat(store.decideApproval("ap_4", "p_admin", true, expiresAt).state())
                    .isEqualTo(ApprovalState.EXPIRED);
            assertThat(store.findApproval("ap_4")).get()
                    .extracting(ToolApproval::state)
                    .isEqualTo(ApprovalState.EXPIRED);
        }
    }

    @Test
    void permissionStoreReadsActiveRolesAndGrants() {
        try (PostgresDatabase database = open()) {
            seed(database, ACTOR.tenantId(), ACTOR.principalId(), 51004);
            insertRole(database, ACTOR.tenantId(), ACTOR.principalId(), "member", "ACTIVE");
            insertGrant(database, ACTOR.tenantId(), ACTOR.principalId(), "read", "READ");
            JdbcToolPermissionStore permissions =
                    new JdbcToolPermissionStore(database.connections());

            assertThat(permissions.hasActiveRole(ACTOR.tenantId(), ACTOR.principalId())).isTrue();
            assertThat(permissions.findGrant(
                    ACTOR.tenantId(), ACTOR.principalId(), "read")).get()
                    .extracting(grant -> grant.maxRisk())
                    .isEqualTo(ToolRisk.READ);

            insertRole(database, ACTOR.tenantId(), ACTOR.principalId(), "member", "DISABLED");
            assertThat(permissions.hasActiveRole(ACTOR.tenantId(), ACTOR.principalId())).isFalse();
        }
    }

    private static void seed(PostgresDatabase database, String tenantId, String principalId,
                             int uid) {
        database.connections().inTransaction(() -> {
            try (PreparedStatement tenant = database.connections().with(connection ->
                    connection.prepareStatement(
                            "INSERT INTO tenants (tenant_id, name, status) "
                                    + "VALUES (?, 'Guard', 'ACTIVE') ON CONFLICT DO NOTHING"));
                 PreparedStatement principal = database.connections().with(connection ->
                         connection.prepareStatement(
                                 "INSERT INTO principals (principal_id, tenant_id, kind, "
                                         + "display_name, os_uid, status) "
                                         + "VALUES (?, ?, 'HUMAN', ?, ?, 'ACTIVE') "
                                         + "ON CONFLICT DO NOTHING"))) {
                tenant.setString(1, tenantId);
                tenant.executeUpdate();
                principal.setString(1, principalId);
                principal.setString(2, tenantId);
                principal.setString(3, principalId);
                principal.setInt(4, uid);
                principal.executeUpdate();
            } catch (SQLException failure) {
                throw new PersistenceException("seed 失败", failure);
            }
            return null;
        });
    }

    private static void insertRole(PostgresDatabase database, String tenantId, String principalId,
                                   String role, String status) {
        database.connections().inTransaction(() -> {
            try (PreparedStatement insert = database.connections().with(connection ->
                    connection.prepareStatement(
                            "INSERT INTO principal_roles "
                                    + "(tenant_id, principal_id, role, status) VALUES (?, ?, ?, ?) "
                                    + "ON CONFLICT (tenant_id, principal_id, role) "
                                    + "DO UPDATE SET status = EXCLUDED.status"))) {
                insert.setString(1, tenantId);
                insert.setString(2, principalId);
                insert.setString(3, role);
                insert.setString(4, status);
                insert.executeUpdate();
            } catch (SQLException failure) {
                throw new PersistenceException("insert role 失败", failure);
            }
            return null;
        });
    }

    private static void insertGrant(PostgresDatabase database, String tenantId,
                                    String principalId, String tool, String maxRisk) {
        database.connections().inTransaction(() -> {
            try (PreparedStatement insert = database.connections().with(connection ->
                    connection.prepareStatement(
                            "INSERT INTO principal_tool_grants "
                                    + "(tenant_id, principal_id, tool, max_risk) "
                                    + "VALUES (?, ?, ?, ?) ON CONFLICT DO NOTHING"))) {
                insert.setString(1, tenantId);
                insert.setString(2, principalId);
                insert.setString(3, tool);
                insert.setString(4, maxRisk);
                insert.executeUpdate();
            } catch (SQLException failure) {
                throw new PersistenceException("insert grant 失败", failure);
            }
            return null;
        });
    }

}
