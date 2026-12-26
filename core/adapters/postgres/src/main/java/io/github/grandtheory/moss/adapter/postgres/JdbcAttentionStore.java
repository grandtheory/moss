package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;

/** attention_items 表的 JDBC 实现；dedupe 只在 OPEN 内由部分唯一索引兜底。 */
public final class JdbcAttentionStore implements AttentionStore {

    private static final String COLUMNS = """
            attention_id, tenant_id, principal_id, task_id, session_id, producer, kind,
            state, title, body, payload, actions, dismissible, dedupe_key, expires_at,
            created_at, updated_at, resolved_at, resolved_by, assignment_id
            """;

    private final JdbcConnections connections;

    public JdbcAttentionStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public AttentionItem create(AttentionItem item) {
        return connections.inTransaction(() -> {
            // 部分唯一索引只在 OPEN 内生效；冲突行可能在本事务第一次查找前被
            // 另一条路径关闭，因此允许重试一次 INSERT，而不是直接 500。
            for (int attempt = 0; attempt < 2; attempt++) {
                if (insert(item) == 1) {
                    return item;
                }
                if (item.dedupeKey() == null) {
                    throw new PersistenceException(
                            "Attention id 冲突: " + item.attentionId());
                }
                var existing = connections.with(connection -> findByDedupe(connection,
                        item.tenantId(), item.principalId(), item.producer(),
                        item.kind(), item.dedupeKey()));
                if (existing.isPresent()) {
                    return existing.get();
                }
            }
            throw new PersistenceException(
                    "Attention 去重冲突但找不到已有项: " + item.dedupeKey());
        });
    }

    private int insert(AttentionItem item) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO attention_items (
                        attention_id, tenant_id, principal_id, task_id, session_id,
                        producer, kind, state, title, body, payload, actions,
                        dismissible, dedupe_key, expires_at,
                        created_at, updated_at, resolved_at, resolved_by, assignment_id)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb,
                            ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT DO NOTHING
                    """)) {
                statement.setString(1, item.attentionId());
                statement.setString(2, item.tenantId());
                statement.setString(3, item.principalId());
                statement.setString(4, item.taskId());
                statement.setString(5, item.sessionId());
                statement.setString(6, item.producer());
                statement.setString(7, item.kind());
                statement.setString(8, item.state().name());
                statement.setString(9, item.title());
                statement.setString(10, item.body());
                statement.setString(11, item.payload());
                statement.setString(12, item.actions());
                statement.setBoolean(13, item.dismissible());
                statement.setString(14, item.dedupeKey());
                statement.setTimestamp(15, item.expiresAt() == null
                        ? null : Timestamp.from(item.expiresAt()));
                statement.setTimestamp(16, Timestamp.from(item.createdAt()));
                statement.setTimestamp(17, Timestamp.from(item.updatedAt()));
                statement.setTimestamp(18, null);
                statement.setString(19, null);
                statement.setString(20, item.assignmentId());
                return statement.executeUpdate();
            }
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
    public List<AttentionItem> list(String tenantId, String principalId, AttentionQuery query) {
        return query(tenantId, principalId, query, null, null);
    }

    @Override
    public List<AttentionItem> listPage(String tenantId, String principalId,
                                        AttentionQuery query, Instant beforeCreatedAt,
                                        String beforeId) {
        return query(tenantId, principalId, query, beforeCreatedAt, beforeId);
    }

    private List<AttentionItem> query(String tenantId, String principalId, AttentionQuery query,
                                      Instant beforeCreatedAt, String beforeId) {
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS
                + " FROM attention_items WHERE tenant_id = ? AND principal_id = ?");
        List<Object> params = new ArrayList<>();
        params.add(tenantId);
        params.add(principalId);
        if (query.state() != null) {
            sql.append(" AND state = ?");
            params.add(query.state().name());
        }
        if (query.producer() != null) {
            sql.append(" AND producer = ?");
            params.add(query.producer());
        }
        if (query.kind() != null) {
            sql.append(" AND kind = ?");
            params.add(query.kind());
        }
        if (query.taskId() != null) {
            sql.append(" AND task_id = ?");
            params.add(query.taskId());
        }
        if (query.sessionId() != null) {
            sql.append(" AND session_id = ?");
            params.add(query.sessionId());
        }
        if (query.expiresBefore() != null) {
            sql.append(" AND expires_at IS NOT NULL AND expires_at <= ?");
            params.add(Timestamp.from(query.expiresBefore()));
        }
        if (beforeCreatedAt != null) {
            sql.append(" AND (created_at < ? OR (created_at = ? AND attention_id > ?))");
            params.add(Timestamp.from(beforeCreatedAt));
            params.add(Timestamp.from(beforeCreatedAt));
            params.add(beforeId == null ? "" : beforeId);
        }
        sql.append(" ORDER BY created_at DESC, attention_id LIMIT ?");
        params.add(query.limit());
        String statementSql = sql.toString();
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(statementSql)) {
                for (int i = 0; i < params.size(); i++) {
                    statement.setObject(i + 1, params.get(i));
                }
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
    public void transition(String attentionId, AttentionState to, String by, Instant at) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE attention_items
                    SET state = ?, resolved_at = ?, resolved_by = ?, updated_at = ?
                    WHERE attention_id = ? AND state = 'OPEN'
                    """)) {
                statement.setString(1, to.name());
                statement.setTimestamp(2, Timestamp.from(at));
                statement.setString(3, by);
                statement.setTimestamp(4, Timestamp.from(at));
                statement.setString(5, attentionId);
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("Attention 不存在或已处理: " + attentionId);
                }
                return null;
            }
        });
    }

    @Override
    public boolean hasOpenAssignment(String assignmentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT 1 FROM attention_items
                    WHERE assignment_id = ? AND state = 'OPEN'
                    LIMIT 1
                    """)) {
                statement.setString(1, assignmentId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    private static Optional<AttentionItem> findByDedupe(
            java.sql.Connection connection, String tenantId, String principalId,
            String producer, String kind, String dedupeKey) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT
                    """ + COLUMNS + """
                FROM attention_items
                WHERE tenant_id = ? AND principal_id = ? AND producer = ? AND kind = ?
                  AND dedupe_key = ? AND state = 'OPEN'
                """)) {
            statement.setString(1, tenantId);
            statement.setString(2, principalId);
            statement.setString(3, producer);
            statement.setString(4, kind);
            statement.setString(5, dedupeKey);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(map(rows)) : Optional.empty();
            }
        }
    }

    private static AttentionItem map(ResultSet rows) throws SQLException {
        Timestamp resolved = rows.getTimestamp("resolved_at");
        Timestamp expires = rows.getTimestamp("expires_at");
        return new AttentionItem(
                rows.getString("attention_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("task_id"),
                rows.getString("session_id"),
                rows.getString("producer"),
                rows.getString("kind"),
                AttentionState.valueOf(rows.getString("state")),
                rows.getString("title"),
                rows.getString("body"),
                rows.getString("payload"),
                rows.getString("actions"),
                rows.getBoolean("dismissible"),
                rows.getString("dedupe_key"),
                expires == null ? null : expires.toInstant(),
                rows.getTimestamp("created_at").toInstant(),
                rows.getTimestamp("updated_at").toInstant(),
                resolved == null ? null : resolved.toInstant(),
                rows.getString("resolved_by"),
                rows.getString("assignment_id"));
    }
}
