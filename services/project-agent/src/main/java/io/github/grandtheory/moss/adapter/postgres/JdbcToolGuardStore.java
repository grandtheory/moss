package io.github.grandtheory.moss.adapter.postgres;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.application.toolguard.ApprovalState;
import io.github.grandtheory.moss.application.toolguard.ResourceKind;
import io.github.grandtheory.moss.application.toolguard.ResourceRef;
import io.github.grandtheory.moss.application.toolguard.ToolActor;
import io.github.grandtheory.moss.application.toolguard.ToolApproval;
import io.github.grandtheory.moss.application.toolguard.ToolApprovalDraft;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorization;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorizationDraft;
import io.github.grandtheory.moss.application.toolguard.ToolDecision;
import io.github.grandtheory.moss.application.toolguard.ToolGuardStore;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.application.toolguard.ToolScope;

/** PG 的授权/审批/派发存储；授权与审批在同一事务内写入。 */
public final class JdbcToolGuardStore implements ToolGuardStore {

    private final JdbcConnections connections;

    public JdbcToolGuardStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public ToolAuthorization record(ToolAuthorizationDraft draft,
                                    ToolApprovalDraft approvalOrNull) {
        connections.inTransaction(() -> {
            Connection connection = connections.with(conn -> conn);
            try {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO tool_authorizations (id, tenant_id, principal_id, workspace_id, "
                                + "agent_id, session_id, turn_id, tool_call_id, tool, scope, risk, path, "
                                + "args_digest, resource_owner_principal_id, resource_kind, resource_id, "
                                + "decision, reason, approval_id, created_at) "
                                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
                    bindAuthorization(insert, draft);
                    insert.executeUpdate();
                }
                if (approvalOrNull != null) {
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO tool_approvals (id, authorization_id, state, "
                                    + "requester_principal_id, resource_owner_principal_id, "
                                    + "approver_principal_id, expires_at, created_at) "
                                    + "VALUES (?, ?, 'PENDING', ?, ?, ?, ?, ?)")) {
                        insert.setString(1, approvalOrNull.id());
                        insert.setString(2, approvalOrNull.authorizationId());
                        insert.setString(3, approvalOrNull.requesterPrincipalId());
                        insert.setString(4, approvalOrNull.resourceOwnerPrincipalId());
                        insert.setString(5, approvalOrNull.approverPrincipalId());
                        insert.setTimestamp(6, Timestamp.from(approvalOrNull.expiresAt()));
                        insert.setTimestamp(7, Timestamp.from(approvalOrNull.createdAt()));
                        insert.executeUpdate();
                    }
                }
                return null;
            } catch (SQLException failure) {
                throw new PersistenceException("写入工具授权失败", failure);
            }
        });
        return draft.toAuthorization();
    }

    @Override
    public Optional<ToolAuthorization> find(String authorizationId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM tool_authorizations WHERE id = ?")) {
                statement.setString(1, authorizationId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(authorization(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<ToolAuthorization> findByToolCall(String turnId, String toolCallId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM tool_authorizations WHERE turn_id = ? AND tool_call_id = ?")) {
                statement.setString(1, turnId);
                statement.setString(2, toolCallId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(authorization(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<ToolApproval> findApproval(String approvalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM tool_approvals WHERE id = ?")) {
                statement.setString(1, approvalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(approval(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public ToolApproval decideApproval(String approvalId, String approverPrincipalId,
                                       boolean approved, Instant at) {
        return connections.inTransaction(() -> {
            ToolApproval current = lockApproval(approvalId);
            if (current.state() != ApprovalState.PENDING) {
                throw new IllegalStateException("approval not pending");
            }
            if (!at.isBefore(current.expiresAt())) {
                // 在事务内更新并正常返回，让 EXPIRED 随事务提交；
                // 不能 update 后抛异常，否则 inTransaction 会把它回滚掉。
                connections.with(connection -> {
                    try (PreparedStatement statement = connection.prepareStatement(
                            "UPDATE tool_approvals SET state = 'EXPIRED' WHERE id = ?")) {
                        statement.setString(1, approvalId);
                        statement.executeUpdate();
                    }
                    return null;
                });
                return lockApproval(approvalId);
            }
            connections.with(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE tool_approvals SET state = ?, decided_by = ?, decided_at = ? "
                                + "WHERE id = ?")) {
                    statement.setString(1, approved ? "APPROVED" : "DENIED");
                    statement.setString(2, approverPrincipalId);
                    statement.setTimestamp(3, Timestamp.from(at));
                    statement.setString(4, approvalId);
                    statement.executeUpdate();
                }
                return null;
            });
            return lockApproval(approvalId);
        });
    }

    @Override
    public ToolApproval expireApproval(String approvalId, Instant at) {
        return connections.inTransaction(() -> {
            connections.with(connection -> {
                try (PreparedStatement statement = connection.prepareStatement(
                        "UPDATE tool_approvals SET state = 'EXPIRED' "
                                + "WHERE id = ? AND state = 'PENDING' AND expires_at <= ?")) {
                    statement.setString(1, approvalId);
                    statement.setTimestamp(2, Timestamp.from(at));
                    statement.executeUpdate();
                }
                return null;
            });
            return lockApproval(approvalId);
        });
    }

    @Override
    public boolean isDispatched(String authorizationId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM tool_dispatches WHERE authorization_id = ?")) {
                statement.setString(1, authorizationId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    @Override
    public void markDispatched(String authorizationId, Instant at) {
        connections.inTransaction(() -> {
            Connection connection = connections.with(conn -> conn);
            try {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO tool_dispatches (id, authorization_id, tool_call_id, dispatched_at) "
                                + "SELECT ?, id, tool_call_id, ? FROM tool_authorizations WHERE id = ?")) {
                    insert.setString(1, "td_" + authorizationId);
                    insert.setTimestamp(2, Timestamp.from(at));
                    insert.setString(3, authorizationId);
                    insert.executeUpdate();
                }
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE tool_approvals SET consumed_at = ? "
                                + "WHERE authorization_id = ? AND state = 'APPROVED' "
                                + "AND consumed_at IS NULL")) {
                    update.setTimestamp(1, Timestamp.from(at));
                    update.setString(2, authorizationId);
                    update.executeUpdate();
                }
                return null;
            } catch (SQLException failure) {
                throw new PersistenceException("写入派发失败", failure);
            }
        });
    }

    private ToolApproval lockApproval(String approvalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT * FROM tool_approvals WHERE id = ? FOR UPDATE")) {
                statement.setString(1, approvalId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw new PersistenceException("审批不存在", null);
                    }
                    return approval(rows);
                }
            }
        });
    }

    private static void bindAuthorization(PreparedStatement insert,
                                          ToolAuthorizationDraft draft) throws SQLException {
        insert.setString(1, draft.id());
        insert.setString(2, draft.actor().tenantId());
        insert.setString(3, draft.actor().principalId());
        insert.setString(4, draft.actor().workspaceId());
        insert.setString(5, draft.actor().agentId());
        insert.setString(6, draft.sessionId());
        insert.setString(7, draft.turnId());
        insert.setString(8, draft.toolCallId());
        insert.setString(9, draft.tool());
        insert.setString(10, draft.scope() == null ? null : draft.scope().name());
        insert.setString(11, draft.risk() == null ? null : draft.risk().name());
        insert.setString(12, draft.path());
        insert.setString(13, draft.argsDigest());
        insert.setString(14, draft.resource() == null ? null
                : draft.resource().ownerPrincipalId());
        insert.setString(15, draft.resource() == null ? null : draft.resource().kind().name());
        insert.setString(16, draft.resource() == null ? null : draft.resource().resourceId());
        insert.setString(17, draft.decision().name());
        insert.setString(18, draft.reason());
        insert.setString(19, draft.approvalId());
        insert.setTimestamp(20, Timestamp.from(draft.createdAt()));
    }

    private static ToolAuthorization authorization(ResultSet rows) throws SQLException {
        String resourceKind = rows.getString("resource_kind");
        ResourceRef resource = resourceKind == null ? null : new ResourceRef(
                rows.getString("resource_owner_principal_id"),
                ResourceKind.valueOf(resourceKind),
                rows.getString("resource_id"));
        String scope = rows.getString("scope");
        String risk = rows.getString("risk");
        return new ToolAuthorization(
                rows.getString("id"),
                new ToolActor(rows.getString("tenant_id"), rows.getString("principal_id"),
                        rows.getString("workspace_id"), rows.getString("agent_id")),
                rows.getString("session_id"),
                rows.getString("turn_id"),
                rows.getString("tool_call_id"),
                rows.getString("tool"),
                scope == null ? null : ToolScope.valueOf(scope),
                risk == null ? null : ToolRisk.valueOf(risk),
                rows.getString("path"),
                rows.getString("args_digest"),
                resource,
                ToolDecision.Outcome.valueOf(rows.getString("decision")),
                rows.getString("reason"),
                rows.getString("approval_id"),
                instant(rows, "created_at"));
    }

    private static ToolApproval approval(ResultSet rows) throws SQLException {
        return new ToolApproval(
                rows.getString("id"),
                rows.getString("authorization_id"),
                ApprovalState.valueOf(rows.getString("state")),
                rows.getString("requester_principal_id"),
                rows.getString("resource_owner_principal_id"),
                rows.getString("approver_principal_id"),
                instant(rows, "expires_at"),
                rows.getString("decided_by"),
                instant(rows, "decided_at"),
                instant(rows, "consumed_at"),
                instant(rows, "created_at"));
    }

    private static Instant instant(ResultSet rows, String column) throws SQLException {
        Timestamp value = rows.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
