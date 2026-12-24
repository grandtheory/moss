package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.MainWakeupStore;
import io.github.grandtheory.moss.domain.MainWakeup;
import io.github.grandtheory.moss.domain.MainWakeupStatus;

public final class JdbcMainWakeupStore implements MainWakeupStore {

    private static final String COLUMNS = """
            wakeup_id, tenant_id, principal_id, main_session_id, assignment_id,
            report_id, status, attempts, claimed_by, claim_id, claimed_at,
            lease_until, created_at, delivered_at
            """;

    private final JdbcConnections connections;

    public JdbcMainWakeupStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public MainWakeup createIfAbsent(MainWakeup wakeup) {
        return connections.inTransaction(() -> {
            int inserted = connections.with(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("""
                        INSERT INTO main_wakeups (
                            wakeup_id, tenant_id, principal_id, main_session_id,
                            assignment_id, report_id, status, attempts, claimed_by,
                            claim_id, claimed_at, lease_until, created_at, delivered_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (assignment_id, report_id) DO NOTHING
                        """)) {
                    statement.setString(1, wakeup.wakeupId());
                    statement.setString(2, wakeup.tenantId());
                    statement.setString(3, wakeup.principalId());
                    statement.setString(4, wakeup.mainSessionId());
                    statement.setString(5, wakeup.assignmentId());
                    statement.setString(6, wakeup.reportId());
                    statement.setString(7, wakeup.status().name());
                    statement.setInt(8, wakeup.attempts());
                    statement.setString(9, wakeup.claimedBy());
                    statement.setString(10, wakeup.claimId());
                    statement.setTimestamp(11, ts(wakeup.claimedAt()));
                    statement.setTimestamp(12, ts(wakeup.leaseUntil()));
                    statement.setTimestamp(13, Timestamp.from(wakeup.createdAt()));
                    statement.setTimestamp(14, ts(wakeup.deliveredAt()));
                    return statement.executeUpdate();
                }
            });
            if (inserted == 1) {
                return wakeup;
            }
            return connections.with(connection -> {
                try (PreparedStatement statement = connection.prepareStatement("""
                        SELECT """ + COLUMNS + """
                        FROM main_wakeups WHERE assignment_id = ? AND report_id = ?
                        """)) {
                    statement.setString(1, wakeup.assignmentId());
                    statement.setString(2, wakeup.reportId());
                    try (ResultSet rows = statement.executeQuery()) {
                        return rows.next() ? map(rows) : wakeup;
                    }
                }
            });
        });
    }

    @Override
    public Optional<MainWakeup> find(String wakeupId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM main_wakeups WHERE wakeup_id = ?")) {
                statement.setString(1, wakeupId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<MainWakeup> listByMainSession(String tenantId, String principalId,
                                              String mainSessionId, int limit) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT """ + COLUMNS + """
                    FROM main_wakeups
                    WHERE tenant_id = ? AND principal_id = ? AND main_session_id = ?
                    ORDER BY created_at, wakeup_id
                    LIMIT ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, mainSessionId);
                statement.setInt(4, limit);
                try (ResultSet rows = statement.executeQuery()) {
                    List<MainWakeup> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public Optional<MainWakeup> claimNext(String tenantId, String principalId,
                                          String mainSessionId, String runtimeId,
                                          String claimId, Instant now, Instant leaseUntil) {
        return connections.inTransaction(() -> connections.with(connection -> {
            String wakeupId;
            try (PreparedStatement select = connection.prepareStatement("""
                    SELECT wakeup_id FROM main_wakeups
                    WHERE tenant_id = ? AND principal_id = ? AND main_session_id = ?
                      AND attempts < ?
                      AND (status = 'PENDING'
                           OR (status = 'CLAIMED' AND lease_until IS NOT NULL AND lease_until <= ?))
                    ORDER BY created_at, wakeup_id
                    LIMIT 1
                    FOR UPDATE SKIP LOCKED
                    """)) {
                select.setString(1, tenantId);
                select.setString(2, principalId);
                select.setString(3, mainSessionId);
                select.setInt(4, MainWakeup.MAX_ATTEMPTS);
                select.setTimestamp(5, Timestamp.from(now));
                try (ResultSet rows = select.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    wakeupId = rows.getString("wakeup_id");
                }
            }
            try (PreparedStatement update = connection.prepareStatement("""
                    UPDATE main_wakeups
                    SET status = 'CLAIMED', attempts = attempts + 1,
                        claimed_by = ?, claim_id = ?, claimed_at = ?, lease_until = ?
                    WHERE wakeup_id = ?
                    """)) {
                update.setString(1, runtimeId);
                update.setString(2, claimId);
                update.setTimestamp(3, Timestamp.from(now));
                update.setTimestamp(4, Timestamp.from(leaseUntil));
                update.setString(5, wakeupId);
                update.executeUpdate();
            }
            try (PreparedStatement read = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM main_wakeups WHERE wakeup_id = ?")) {
                read.setString(1, wakeupId);
                try (ResultSet rows = read.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        }));
    }

    @Override
    public boolean updateIfClaim(MainWakeup next, String claimId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE main_wakeups SET status = ?, attempts = ?, claimed_by = ?,
                        claim_id = ?, claimed_at = ?, lease_until = ?, delivered_at = ?
                    WHERE wakeup_id = ? AND claim_id = ?
                    """)) {
                statement.setString(1, next.status().name());
                statement.setInt(2, next.attempts());
                statement.setString(3, next.claimedBy());
                statement.setString(4, next.claimId());
                statement.setTimestamp(5, ts(next.claimedAt()));
                statement.setTimestamp(6, ts(next.leaseUntil()));
                statement.setTimestamp(7, ts(next.deliveredAt()));
                statement.setString(8, next.wakeupId());
                statement.setString(9, claimId);
                return statement.executeUpdate() == 1;
            }
        });
    }

    private static Timestamp ts(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static MainWakeup map(ResultSet rows) throws SQLException {
        return new MainWakeup(
                rows.getString("wakeup_id"), rows.getString("tenant_id"),
                rows.getString("principal_id"), rows.getString("main_session_id"),
                rows.getString("assignment_id"), rows.getString("report_id"),
                MainWakeupStatus.valueOf(rows.getString("status")),
                rows.getInt("attempts"), rows.getString("claimed_by"),
                rows.getString("claim_id"), instant(rows.getTimestamp("claimed_at")),
                instant(rows.getTimestamp("lease_until")),
                rows.getTimestamp("created_at").toInstant(),
                instant(rows.getTimestamp("delivered_at")));
    }
}
