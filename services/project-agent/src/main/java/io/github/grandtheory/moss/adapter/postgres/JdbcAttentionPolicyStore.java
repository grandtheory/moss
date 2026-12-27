package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;

import io.github.grandtheory.moss.application.port.AttentionPolicyStore;
import io.github.grandtheory.moss.domain.AttentionPolicy;

/** attention_policies 表的 JDBC 实现。 */
public final class JdbcAttentionPolicyStore implements AttentionPolicyStore {

    private final JdbcConnections connections;

    public JdbcAttentionPolicyStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public List<AttentionPolicy> list(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT producer, kind, enabled, ttl_seconds, updated_at
                    FROM attention_policies
                    WHERE tenant_id = ? AND principal_id = ?
                    ORDER BY producer, kind
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<AttentionPolicy> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public boolean insertIfAbsent(String tenantId, String principalId, AttentionPolicy policy) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO attention_policies (
                        tenant_id, principal_id, producer, kind, enabled, ttl_seconds, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, principal_id, producer, kind) DO NOTHING
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, policy.producer());
                statement.setString(4, policy.kind());
                statement.setBoolean(5, policy.enabled());
                if (policy.ttlSeconds() == null) {
                    statement.setNull(6, java.sql.Types.INTEGER);
                } else {
                    statement.setInt(6, policy.ttlSeconds());
                }
                statement.setTimestamp(7, Timestamp.from(policy.updatedAt()));
                return statement.executeUpdate() == 1;
            }
        });
    }

    @Override
    public void save(String tenantId, String principalId, AttentionPolicy policy) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO attention_policies (
                        tenant_id, principal_id, producer, kind, enabled, ttl_seconds, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, principal_id, producer, kind)
                    DO UPDATE SET enabled = EXCLUDED.enabled,
                                  ttl_seconds = EXCLUDED.ttl_seconds,
                                  updated_at = EXCLUDED.updated_at
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, policy.producer());
                statement.setString(4, policy.kind());
                statement.setBoolean(5, policy.enabled());
                if (policy.ttlSeconds() == null) {
                    statement.setNull(6, java.sql.Types.INTEGER);
                } else {
                    statement.setInt(6, policy.ttlSeconds());
                }
                statement.setTimestamp(7, Timestamp.from(policy.updatedAt()));
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static AttentionPolicy map(ResultSet rows) throws SQLException {
        int ttl = rows.getInt("ttl_seconds");
        Integer ttlSeconds = rows.wasNull() ? null : ttl;
        return new AttentionPolicy(
                rows.getString("producer"),
                rows.getString("kind"),
                rows.getBoolean("enabled"),
                ttlSeconds,
                rows.getTimestamp("updated_at").toInstant());
    }
}
