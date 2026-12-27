package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AssignmentStore;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;

/** assignments / assignment_deliveries / assignment_reports 的 JDBC 实现。 */
public final class JdbcAssignmentStore implements AssignmentStore {

    private static final String ASSIGNMENT_COLUMNS = """
            assignment_id, tenant_id, principal_id, workspace_id, node_id,
            dispatcher_session_id, target_session_id, request_id, mode, title,
            brief_message_id, created_at, cancel_requested_at, cancelled_at, cancel_reason
            """;

    private static final String DELIVERY_COLUMNS = """
            delivery_id, assignment_id, node_id, attempt_no, lease_id,
            dispatched_at, acked_at, lease_expires_at, failed_at, failure_code,
            reconciled_at
            """;

    private static final String ASSIGNMENT_COLUMNS_ALIASED = """
            a.assignment_id, a.tenant_id, a.principal_id, a.workspace_id, a.node_id,
            a.dispatcher_session_id, a.target_session_id, a.request_id, a.mode, a.title,
            a.brief_message_id, a.created_at, a.cancel_requested_at, a.cancelled_at,
            a.cancel_reason
            """;

    private static final String REPORT_COLUMNS = """
            report_id, assignment_id, kind, summary, artifact_refs, reported_at,
            source_session_id, source_turn_id, message_id
            """;

    private final JdbcConnections connections;

    public JdbcAssignmentStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Assignment createIfAbsent(Assignment assignment) {
        return connections.inTransaction(() -> {
            int inserted = connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO assignments (
                            assignment_id, tenant_id, principal_id, workspace_id, node_id,
                            dispatcher_session_id, target_session_id, request_id, mode, title,
                            brief_message_id, created_at, cancel_requested_at, cancelled_at,
                            cancel_reason)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, principal_id, request_id) DO NOTHING
                        """)) {
                    bindAssignment(statement, assignment, false);
                    return statement.executeUpdate();
                }
            });
            if (inserted == 1) {
                return assignment;
            }
            return findByRequestId(assignment.tenantId(), assignment.principalId(),
                    assignment.requestId()).orElseThrow(() -> new PersistenceException(
                            "Assignment 冲突但找不到已有行: " + assignment.requestId()));
        });
    }

    @Override
    public Optional<Assignment> find(String assignmentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + ASSIGNMENT_COLUMNS + " FROM assignments WHERE assignment_id = ?")) {
                statement.setString(1, assignmentId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapAssignment(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<Assignment> findByRequestId(String tenantId, String principalId,
                                                String requestId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + ASSIGNMENT_COLUMNS + """
                    FROM assignments
                    WHERE tenant_id = ? AND principal_id = ? AND request_id = ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, requestId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapAssignment(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<Assignment> listByDispatcher(String tenantId, String principalId,
                                             String dispatcherSessionId, int limit) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + ASSIGNMENT_COLUMNS + """
                    FROM assignments
                    WHERE tenant_id = ? AND principal_id = ? AND dispatcher_session_id = ?
                    ORDER BY created_at DESC, assignment_id
                    LIMIT ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, dispatcherSessionId);
                statement.setInt(4, Math.max(0, limit));
                return listAssignments(statement);
            }
        });
    }

    @Override
    public List<Assignment> listByTarget(String tenantId, String principalId,
                                         String targetSessionId, int limit) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + ASSIGNMENT_COLUMNS + """
                    FROM assignments
                    WHERE tenant_id = ? AND principal_id = ? AND target_session_id = ?
                    ORDER BY created_at DESC, assignment_id
                    LIMIT ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, targetSessionId);
                statement.setInt(4, Math.max(0, limit));
                return listAssignments(statement);
            }
        });
    }

    @Override
    public List<Assignment> listByTask(String tenantId, String principalId,
                                       String taskId, int limit) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + ASSIGNMENT_COLUMNS_ALIASED + """
                    FROM assignments a
                    JOIN sessions s ON s.session_id = a.target_session_id
                    WHERE a.tenant_id = ? AND a.principal_id = ? AND s.task_id = ?
                    ORDER BY a.created_at DESC, a.assignment_id
                    LIMIT ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, taskId);
                statement.setInt(4, Math.max(0, limit));
                return listAssignments(statement);
            }
        });
    }

    @Override
    public void updateCancel(Assignment assignment) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE assignments SET
                        cancel_requested_at = ?, cancelled_at = ?, cancel_reason = ?
                    WHERE assignment_id = ?
                    """)) {
                statement.setTimestamp(1, timestamp(assignment.cancelRequestedAt()));
                statement.setTimestamp(2, timestamp(assignment.cancelledAt()));
                statement.setString(3, assignment.cancelReason());
                statement.setString(4, assignment.assignmentId());
                if (statement.executeUpdate() != 1) {
                    throw new PersistenceException("Assignment 不存在: " + assignment.assignmentId());
                }
                return null;
            }
        });
    }

    @Override
    public AssignmentDelivery createDeliveryIfAbsent(AssignmentDelivery delivery) {
        return connections.inTransaction(() -> {
            int inserted = connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO assignment_deliveries (
                            delivery_id, assignment_id, node_id, attempt_no, lease_id,
                            dispatched_at, acked_at, lease_expires_at, failed_at, failure_code,
                            reconciled_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT (assignment_id, attempt_no) DO NOTHING
                        """)) {
                    bindDelivery(statement, delivery);
                    return statement.executeUpdate();
                }
            });
            if (inserted == 1) {
                return delivery;
            }
            return findDelivery(delivery.assignmentId(), delivery.attemptNo())
                    .orElseThrow(() -> new PersistenceException(
                            "Delivery 冲突但找不到已有行: " + delivery.deliveryId()));
        });
    }

    @Override
    public Optional<AssignmentDelivery> findDelivery(String assignmentId, int attemptNo) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + DELIVERY_COLUMNS + """
                    FROM assignment_deliveries
                    WHERE assignment_id = ? AND attempt_no = ?
                    """)) {
                statement.setString(1, assignmentId);
                statement.setInt(2, attemptNo);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapDelivery(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<AssignmentDelivery> listDeliveries(String assignmentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + DELIVERY_COLUMNS + """
                    FROM assignment_deliveries
                    WHERE assignment_id = ?
                    ORDER BY attempt_no
                    """)) {
                statement.setString(1, assignmentId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<AssignmentDelivery> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(mapDelivery(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public List<AssignmentDelivery> listExpiredUnacked(java.time.Instant now, int limit) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + DELIVERY_COLUMNS + """
                    FROM assignment_deliveries
                    WHERE dispatched_at IS NOT NULL
                      AND acked_at IS NULL
                      AND reconciled_at IS NULL
                      AND (lease_expires_at IS NULL OR lease_expires_at <= ?)
                    ORDER BY dispatched_at, delivery_id
                    LIMIT ?
                    """)) {
                statement.setTimestamp(1, Timestamp.from(now));
                statement.setInt(2, Math.max(0, limit));
                try (ResultSet rows = statement.executeQuery()) {
                    List<AssignmentDelivery> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(mapDelivery(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public void updateDelivery(AssignmentDelivery delivery) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE assignment_deliveries SET
                        node_id = ?, lease_id = ?, dispatched_at = ?, acked_at = ?,
                        lease_expires_at = ?, failed_at = ?, failure_code = ?,
                        reconciled_at = ?
                    WHERE assignment_id = ? AND attempt_no = ?
                    """)) {
                statement.setString(1, delivery.nodeId());
                statement.setString(2, delivery.leaseId());
                statement.setTimestamp(3, timestamp(delivery.dispatchedAt()));
                statement.setTimestamp(4, timestamp(delivery.ackedAt()));
                statement.setTimestamp(5, timestamp(delivery.leaseExpiresAt()));
                statement.setTimestamp(6, timestamp(delivery.failedAt()));
                statement.setString(7, delivery.failureCode());
                statement.setTimestamp(8, timestamp(delivery.reconciledAt()));
                statement.setString(9, delivery.assignmentId());
                statement.setInt(10, delivery.attemptNo());
                if (statement.executeUpdate() != 1) {
                    throw new PersistenceException("Delivery 不存在: " + delivery.deliveryId());
                }
                return null;
            }
        });
    }

    @Override
    public AssignmentReport appendReport(AssignmentReport report) {
        return connections.inTransaction(() -> {
            int inserted = connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO assignment_reports (
                            report_id, assignment_id, kind, summary, artifact_refs,
                            reported_at, source_session_id, source_turn_id, message_id)
                        VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                        ON CONFLICT (assignment_id, message_id) DO NOTHING
                        """)) {
                    statement.setString(1, report.reportId());
                    statement.setString(2, report.assignmentId());
                    statement.setString(3, report.kind().dbValue());
                    statement.setString(4, report.summary());
                    statement.setString(5, report.artifactRefs());
                    statement.setTimestamp(6, Timestamp.from(report.reportedAt()));
                    statement.setString(7, report.sourceSessionId());
                    statement.setString(8, report.sourceTurnId());
                    statement.setString(9, report.messageId());
                    return statement.executeUpdate();
                }
            });
            if (inserted == 1) {
                return report;
            }
            return findReport(report.assignmentId(), report.messageId())
                    .orElseThrow(() -> new PersistenceException(
                            "Report 冲突但找不到已有行: " + report.reportId()));
        });
    }

    @Override
    public Optional<AssignmentReport> findReport(String assignmentId, String messageId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + REPORT_COLUMNS + """
                    FROM assignment_reports
                    WHERE assignment_id = ? AND message_id = ?
                    """)) {
                statement.setString(1, assignmentId);
                statement.setString(2, messageId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapReport(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<AssignmentReport> listReports(String assignmentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + REPORT_COLUMNS + """
                    FROM assignment_reports
                    WHERE assignment_id = ?
                    ORDER BY reported_at, report_id
                    """)) {
                statement.setString(1, assignmentId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<AssignmentReport> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(mapReport(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public Optional<AssignmentReport> latestReport(String assignmentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + REPORT_COLUMNS + """
                    FROM assignment_reports
                    WHERE assignment_id = ?
                    ORDER BY reported_at DESC, report_id DESC
                    LIMIT 1
                    """)) {
                statement.setString(1, assignmentId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(mapReport(rows)) : Optional.empty();
                }
            }
        });
    }

    private static void bindAssignment(java.sql.PreparedStatement statement,
                                       Assignment assignment, boolean update)
            throws SQLException {
        statement.setString(1, assignment.assignmentId());
        statement.setString(2, assignment.tenantId());
        statement.setString(3, assignment.principalId());
        statement.setString(4, assignment.workspaceId());
        statement.setString(5, assignment.nodeId());
        statement.setString(6, assignment.dispatcherSessionId());
        statement.setString(7, assignment.targetSessionId());
        statement.setString(8, assignment.requestId());
        statement.setString(9, assignment.mode().dbValue());
        statement.setString(10, assignment.title());
        statement.setString(11, assignment.briefMessageId());
        statement.setTimestamp(12, Timestamp.from(assignment.createdAt()));
        statement.setTimestamp(13, timestamp(assignment.cancelRequestedAt()));
        statement.setTimestamp(14, timestamp(assignment.cancelledAt()));
        statement.setString(15, assignment.cancelReason());
    }

    private static void bindDelivery(java.sql.PreparedStatement statement,
                                     AssignmentDelivery delivery) throws SQLException {
        statement.setString(1, delivery.deliveryId());
        statement.setString(2, delivery.assignmentId());
        statement.setString(3, delivery.nodeId());
        statement.setInt(4, delivery.attemptNo());
        statement.setString(5, delivery.leaseId());
        statement.setTimestamp(6, timestamp(delivery.dispatchedAt()));
        statement.setTimestamp(7, timestamp(delivery.ackedAt()));
        statement.setTimestamp(8, timestamp(delivery.leaseExpiresAt()));
        statement.setTimestamp(9, timestamp(delivery.failedAt()));
        statement.setString(10, delivery.failureCode());
        statement.setTimestamp(11, timestamp(delivery.reconciledAt()));
    }

    private static List<Assignment> listAssignments(java.sql.PreparedStatement statement)
            throws SQLException {
        try (ResultSet rows = statement.executeQuery()) {
            List<Assignment> result = new ArrayList<>();
            while (rows.next()) {
                result.add(mapAssignment(rows));
            }
            return result;
        }
    }

    private static Assignment mapAssignment(ResultSet rows) throws SQLException {
        Timestamp requested = rows.getTimestamp("cancel_requested_at");
        Timestamp cancelled = rows.getTimestamp("cancelled_at");
        return new Assignment(
                rows.getString("assignment_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("workspace_id"),
                rows.getString("node_id"),
                rows.getString("dispatcher_session_id"),
                rows.getString("target_session_id"),
                rows.getString("request_id"),
                AssignmentMode.fromDb(rows.getString("mode")),
                rows.getString("title"),
                rows.getString("brief_message_id"),
                rows.getTimestamp("created_at").toInstant(),
                requested == null ? null : requested.toInstant(),
                cancelled == null ? null : cancelled.toInstant(),
                rows.getString("cancel_reason"));
    }

    private static AssignmentDelivery mapDelivery(ResultSet rows) throws SQLException {
        return new AssignmentDelivery(
                rows.getString("delivery_id"),
                rows.getString("assignment_id"),
                rows.getString("node_id"),
                rows.getInt("attempt_no"),
                rows.getString("lease_id"),
                instant(rows, "dispatched_at"),
                instant(rows, "acked_at"),
                instant(rows, "lease_expires_at"),
                instant(rows, "failed_at"),
                rows.getString("failure_code"),
                instant(rows, "reconciled_at"));
    }

    private static AssignmentReport mapReport(ResultSet rows) throws SQLException {
        return new AssignmentReport(
                rows.getString("report_id"),
                rows.getString("assignment_id"),
                AssignmentReportKind.fromDb(rows.getString("kind")),
                rows.getString("summary"),
                rows.getString("artifact_refs"),
                rows.getTimestamp("reported_at").toInstant(),
                rows.getString("source_session_id"),
                rows.getString("source_turn_id"),
                rows.getString("message_id"));
    }

    private static Timestamp timestamp(java.time.Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private static java.time.Instant instant(ResultSet rows, String column) throws SQLException {
        Timestamp value = rows.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
