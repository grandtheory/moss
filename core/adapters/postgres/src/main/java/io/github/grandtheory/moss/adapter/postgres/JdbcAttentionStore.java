package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionKind;
import io.github.grandtheory.moss.domain.AttentionState;

/** attention_items 表的 JDBC 实现；dedupe_key 冲突时返回已有项。 */
public final class JdbcAttentionStore implements AttentionStore {

    private static final String COLUMNS = """
            attention_id, tenant_id, principal_id, task_id, session_id, kind, state,
            title, body, evidence, actions, dedupe_key, created_at, updated_at,
            resolved_at, resolved_by
            """;

    private final JdbcConnections connections;

    public JdbcAttentionStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public AttentionItem create(AttentionItem item) {
        return connections.inTransaction(() -> {
            int inserted = connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO attention_items (
                            attention_id, tenant_id, principal_id, task_id, session_id,
                            kind, state, title, body, evidence, actions, dedupe_key,
                            created_at, updated_at, resolved_at, resolved_by)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?, ?, ?, ?, ?)
                        ON CONFLICT (tenant_id, principal_id, dedupe_key) DO NOTHING
                        """)) {
                    statement.setString(1, item.attentionId());
                    statement.setString(2, item.tenantId());
                    statement.setString(3, item.principalId());
                    statement.setString(4, item.taskId());
                    statement.setString(5, item.sessionId());
                    statement.setString(6, item.kind().name());
                    statement.setString(7, item.state().name());
                    statement.setString(8, item.title());
                    statement.setString(9, item.body());
                    statement.setString(10, item.evidence());
                    statement.setString(11, item.actions());
                    statement.setString(12, item.dedupeKey());
                    statement.setTimestamp(13, Timestamp.from(item.createdAt()));
                    statement.setTimestamp(14, Timestamp.from(item.updatedAt()));
                    statement.setTimestamp(15, null);
                    statement.setString(16, null);
                    return statement.executeUpdate();
                }
            });
            if (inserted == 1) {
                return item;
            }
            return connections.with(connection -> findByDedupe(
                    connection, item.tenantId(), item.principalId(), item.dedupeKey()))
                    .orElseThrow(() -> new PersistenceException(
                            "Attention 去重冲突但找不到已有项: " + item.dedupeKey()));
        });
    }

    @Override
    public Optional<AttentionItem> find(String attentionId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM attention_items WHERE attention_id = ?")) {
                statement.setString(1, attentionId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<AttentionItem> listOpen(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM attention_items
                    WHERE tenant_id = ? AND principal_id = ? AND state = 'OPEN'
                    ORDER BY created_at DESC, attention_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<AttentionItem> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public void resolve(String attentionId, AttentionState state, String resolvedBy, Instant at) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE attention_items
                    SET state = ?, resolved_at = ?, resolved_by = ?, updated_at = ?
                    WHERE attention_id = ? AND state = 'OPEN'
                    """)) {
                statement.setString(1, state.name());
                statement.setTimestamp(2, Timestamp.from(at));
                statement.setString(3, resolvedBy);
                statement.setTimestamp(4, Timestamp.from(at));
                statement.setString(5, attentionId);
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("Attention 不存在或已处理: " + attentionId);
                }
                return null;
            }
        });
    }

    private static Optional<AttentionItem> findByDedupe(
            java.sql.Connection connection, String tenantId, String principalId, String dedupeKey)
            throws SQLException {
        if (dedupeKey == null) {
            return Optional.empty();
        }
        try (var statement = connection.prepareStatement("""
                SELECT
                    """ + COLUMNS + """
                FROM attention_items
                WHERE tenant_id = ? AND principal_id = ? AND dedupe_key = ?
                """)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            statement.setString(3, dedupeKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(map(rows)) : Optional.empty();
            }
        }
    }

    private static AttentionItem map(ResultSet rows) throws SQLException {
        Timestamp resolved = rows.getTimestamp("resolved_at");
        return new AttentionItem(
                rows.getString("attention_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("task_id"),
                rows.getString("session_id"),
                AttentionKind.valueOf(rows.getString("kind")),
                AttentionState.valueOf(rows.getString("state")),
                rows.getString("title"),
                rows.getString("body"),
                rows.getString("evidence"),
                rows.getString("actions"),
                rows.getString("dedupe_key"),
                rows.getTimestamp("created_at").toInstant(),
                rows.getTimestamp("updated_at").toInstant(),
                resolved == null ? null : resolved.toInstant(),
                rows.getString("resolved_by"));
    }
}
