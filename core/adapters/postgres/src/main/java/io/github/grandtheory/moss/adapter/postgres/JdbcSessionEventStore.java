package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;

/** session_events 表的 append-only 实现；event_id 幂等。 */
public final class JdbcSessionEventStore implements SessionEventStore {

    private final JdbcConnections connections;

    public JdbcSessionEventStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public void append(SessionEvent event) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO session_events (
                        event_id, tenant_id, principal_id, task_id, session_id,
                        type, payload, occurred_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)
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
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public List<SessionEvent> listAfter(String sessionId, long seq, int limit) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT seq, event_id, tenant_id, principal_id, task_id, session_id,
                           type, payload, occurred_at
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
                        result.add(new SessionEvent(
                                rows.getLong("seq"),
                                rows.getString("event_id"),
                                rows.getString("tenant_id"),
                                rows.getString("principal_id"),
                                rows.getString("task_id"),
                                rows.getString("session_id"),
                                SessionEventType.valueOf(rows.getString("type")),
                                rows.getString("payload"),
                                rows.getTimestamp("occurred_at").toInstant()));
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
                           type, payload, occurred_at
                    FROM session_events
                    WHERE session_id = ? AND type = ?
                    ORDER BY seq DESC
                    LIMIT 1
                    """)) {
                statement.setString(1, sessionId);
                statement.setString(2, type.name());
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new SessionEvent(
                            rows.getLong("seq"),
                            rows.getString("event_id"),
                            rows.getString("tenant_id"),
                            rows.getString("principal_id"),
                            rows.getString("task_id"),
                            rows.getString("session_id"),
                            SessionEventType.valueOf(rows.getString("type")),
                            rows.getString("payload"),
                            rows.getTimestamp("occurred_at").toInstant()));
                }
            }
        });
    }
}
