package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventSource;
import io.github.grandtheory.moss.domain.SessionEventType;

/** session_events 表的 append-only 实现；event_id 幂等。 */
public final class JdbcSessionEventStore implements SessionEventStore {

    private final JdbcConnections connections;

    public JdbcSessionEventStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public void append(SessionEvent event) {
        // 同一 session 的事件写入用事务级 advisory lock 串行化，保证 seq 分配顺序等于提交顺序；
        // 否则 PostgreSQL 事务提交乱序会让较小 seq 在更大 seq 发送后才可见，EventPublisher 永久跳过它。
        connections.inTransaction(() -> connections.with(connection -> {
            try (var lock = connection.prepareStatement(
                    "SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
                lock.setString(1, event.sessionId() == null ? "" : event.sessionId());
                lock.execute();
            }
            try (var statement = connection.prepareStatement("""
                    INSERT INTO session_events (
                        event_id, tenant_id, principal_id, task_id, session_id,
                        type, payload, occurred_at, assignment_id, source, message_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?)
                    ON CONFLICT (event_id) DO NOTHING
                    """)) {
                statement.setString(1, event.eventId());
                statement.setString(2, event.tenantId());
                statement.setString(3, event.principalId());
                statement.setString(4, event.taskId());
                statement.setString(5, event.sessionId());
                statement.setString(6, event.type().name());
                statement.setString(7, event.payload());
                statement.setTimestamp(8, Timestamp.from(event.occurredAt()));
                statement.setString(9, event.assignmentId());
                statement.setString(10, event.source().name());
                statement.setString(11, event.messageId());
                statement.executeUpdate();
                return null;
            }
        }));
    }

    @Override
    public void appendAll(List<SessionEvent> batch) {
        if (batch == null || batch.isEmpty()) {
            return;
        }
        connections.inTransaction(() -> {
            for (SessionEvent event : batch) {
                append(event);
            }
            return null;
        });
    }

    @Override
    public List<SessionEvent> listAfter(String sessionId, long seq, int limit) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT seq, event_id, tenant_id, principal_id, task_id, session_id,
                           type, payload, occurred_at, assignment_id, source, message_id
                    FROM session_events
                    WHERE session_id = ? AND seq > ?
                    ORDER BY seq
                    LIMIT ?
                    """)) {
                statement.setString(1, sessionId);
                statement.setLong(2, seq);
                statement.setInt(3, Math.max(0, limit));
                try (ResultSet rows = statement.executeQuery()) {
                    List<SessionEvent> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public Optional<SessionEvent> latestOfType(String sessionId, SessionEventType type) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT seq, event_id, tenant_id, principal_id, task_id, session_id,
                           type, payload, occurred_at, assignment_id, source, message_id
                    FROM session_events
                    WHERE session_id = ? AND type = ?
                    ORDER BY seq DESC
                    LIMIT 1
                    """)) {
                statement.setString(1, sessionId);
                statement.setString(2, type.name());
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<SessionEvent> findByEventId(String eventId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT seq, event_id, tenant_id, principal_id, task_id, session_id,
                           type, payload, occurred_at, assignment_id, source, message_id
                    FROM session_events
                    WHERE event_id = ?
                    """)) {
                statement.setString(1, eventId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public long latestSeq(String sessionId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT COALESCE(MAX(seq), 0)
                    FROM session_events
                    WHERE session_id = ?
                    """)) {
                statement.setString(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    return rows.getLong(1);
                }
            }
        });
    }

    private static SessionEvent map(ResultSet rows) throws SQLException {
        return new SessionEvent(
                rows.getLong("seq"),
                rows.getString("event_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("task_id"),
                rows.getString("session_id"),
                SessionEventType.valueOf(rows.getString("type")),
                rows.getString("payload"),
                rows.getTimestamp("occurred_at").toInstant(),
                rows.getString("assignment_id"),
                SessionEventSource.valueOf(rows.getString("source")),
                rows.getString("message_id"));
    }
}
