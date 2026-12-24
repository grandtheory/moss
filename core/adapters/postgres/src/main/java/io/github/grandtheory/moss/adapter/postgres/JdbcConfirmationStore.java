package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.ConfirmationStore;
import io.github.grandtheory.moss.domain.ConfirmationKind;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationStatus;

public final class JdbcConfirmationStore implements ConfirmationStore {

    private static final String COLUMNS = """
            proposal_id, plan_id, batch_id, target_index, tenant_id, principal_id,
            workspace_id, main_session_id, kind, status, payload, confirm_token_hash,
            expires_at, created_at, confirmed_at, completed_at, claim_id, claimed_by,
            lease_until, error_code, error_message, result
            """;

    private final JdbcConnections connections;

    public JdbcConfirmationStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public ConfirmationProposal create(ConfirmationProposal p) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO confirmation_proposals (
                        proposal_id, plan_id, batch_id, target_index, tenant_id, principal_id,
                        workspace_id, main_session_id, kind, status, payload, confirm_token_hash,
                        expires_at, created_at, confirmed_at, completed_at, claim_id, claimed_by,
                        lease_until, error_code, error_message, result)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb))
                    """)) {
                statement.setString(1, p.proposalId());
                statement.setString(2, p.planId());
                statement.setString(3, p.batchId());
                statement.setInt(4, p.targetIndex());
                statement.setString(5, p.tenantId());
                statement.setString(6, p.principalId());
                statement.setString(7, p.workspaceId());
                statement.setString(8, p.mainSessionId());
                statement.setString(9, p.kind().wire());
                statement.setString(10, p.status().name());
                statement.setString(11, p.payloadJson());
                statement.setString(12, p.confirmTokenHash());
                statement.setTimestamp(13, Timestamp.from(p.expiresAt()));
                statement.setTimestamp(14, Timestamp.from(p.createdAt()));
                statement.setTimestamp(15, ts(p.confirmedAt()));
                statement.setTimestamp(16, ts(p.completedAt()));
                statement.setString(17, p.claimId());
                statement.setString(18, p.claimedBy());
                statement.setTimestamp(19, ts(p.leaseUntil()));
                statement.setString(20, p.errorCode());
                statement.setString(21, p.errorMessage());
                statement.setString(22, p.resultJson());
                statement.executeUpdate();
                return p;
            }
        });
    }

    @Override
    public Optional<ConfirmationProposal> find(String proposalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM confirmation_proposals WHERE proposal_id = ?")) {
                statement.setString(1, proposalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<ConfirmationProposal> listByMainSession(String tenantId, String principalId,
                                                        String mainSessionId, int limit) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT """ + COLUMNS + """
                    FROM confirmation_proposals
                    WHERE tenant_id = ? AND principal_id = ? AND main_session_id = ?
                    ORDER BY created_at, proposal_id
                    LIMIT ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, mainSessionId);
                statement.setInt(4, limit);
                try (ResultSet rows = statement.executeQuery()) {
                    List<ConfirmationProposal> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public boolean updateIfPending(ConfirmationProposal p) {
        return connections.with(connection -> update(connection, p, false));
    }

    @Override
    public boolean updateIfClaim(ConfirmationProposal p, String claimId) {
        return connections.with(connection -> update(connection, p, true, claimId));
    }

    private boolean update(java.sql.Connection connection, ConfirmationProposal p, boolean claim)
            throws SQLException {
        return update(connection, p, claim, null);
    }

    private boolean update(java.sql.Connection connection, ConfirmationProposal p,
                           boolean claim, String claimId) throws SQLException {
        String where = claim
                ? " WHERE proposal_id = ? AND status = 'EXECUTING' AND claim_id = ?"
                : " WHERE proposal_id = ? AND status = 'PENDING'";
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE confirmation_proposals SET
                    status = ?, payload = CAST(? AS jsonb), confirm_token_hash = ?,
                    expires_at = ?, confirmed_at = ?, completed_at = ?, claim_id = ?,
                    claimed_by = ?, lease_until = ?, error_code = ?, error_message = ?,
                    result = CAST(? AS jsonb)
                """ + where)) {
            statement.setString(1, p.status().name());
            statement.setString(2, p.payloadJson());
            statement.setString(3, p.confirmTokenHash());
            statement.setTimestamp(4, Timestamp.from(p.expiresAt()));
            statement.setTimestamp(5, ts(p.confirmedAt()));
            statement.setTimestamp(6, ts(p.completedAt()));
            statement.setString(7, p.claimId());
            statement.setString(8, p.claimedBy());
            statement.setTimestamp(9, ts(p.leaseUntil()));
            statement.setString(10, p.errorCode());
            statement.setString(11, p.errorMessage());
            statement.setString(12, p.resultJson());
            statement.setString(13, p.proposalId());
            if (claim) {
                statement.setString(14, claimId);
            }
            return statement.executeUpdate() == 1;
        }
    }

    @Override
    public Optional<ConfirmationProposal> claimExecutable(
            String tenantId, String principalId, String mainSessionId,
            String runtimeId, String claimId, Instant now, Instant leaseUntil) {
        return connections.inTransaction(() -> connections.with(connection -> {
            String proposalId;
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT proposal_id FROM confirmation_proposals
                    WHERE tenant_id = ? AND principal_id = ? AND main_session_id = ?
                      AND status = 'EXECUTING'
                      AND (lease_until IS NULL OR lease_until <= ?)
                    ORDER BY confirmed_at NULLS FIRST, created_at, proposal_id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """)) {
                select.setString(1, tenantId);
                select.setString(2, principalId);
                select.setString(3, mainSessionId);
                select.setTimestamp(4, Timestamp.from(now));
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    proposalId = rows.getString("proposal_id");
                }
            }
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE confirmation_proposals
                    SET claim_id = ?, claimed_by = ?, lease_until = ?
                    WHERE proposal_id = ?
                    """)) {
                update.setString(1, claimId);
                update.setString(2, runtimeId);
                update.setTimestamp(3, Timestamp.from(leaseUntil));
                update.setString(4, proposalId);
                update.executeUpdate();
            }
            try (PreparedStatement read = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM confirmation_proposals WHERE proposal_id = ?")) {
                read.setString(1, proposalId);
                try (ResultSet rows = read.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        }));
    }

    private static Timestamp ts(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static ConfirmationProposal map(ResultSet rows) throws SQLException {
        return new ConfirmationProposal(
                rows.getString("proposal_id"), rows.getString("plan_id"),
                rows.getString("batch_id"), rows.getInt("target_index"),
                rows.getString("tenant_id"), rows.getString("principal_id"),
                rows.getString("workspace_id"), rows.getString("main_session_id"),
                ConfirmationKind.fromWire(rows.getString("kind")),
                ConfirmationStatus.valueOf(rows.getString("status")),
                rows.getString("payload"), rows.getString("confirm_token_hash"),
                rows.getTimestamp("expires_at").toInstant(),
                rows.getTimestamp("created_at").toInstant(),
                instant(rows.getTimestamp("confirmed_at")),
                instant(rows.getTimestamp("completed_at")),
                rows.getString("claim_id"), rows.getString("claimed_by"),
                instant(rows.getTimestamp("lease_until")),
                rows.getString("error_code"), rows.getString("error_message"),
                rows.getString("result"));
    }
}
