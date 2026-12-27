package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.NodePreferenceStore;
import io.github.grandtheory.moss.domain.PrincipalNodePreference;

public final class JdbcNodePreferenceStore implements NodePreferenceStore {

    private final JdbcConnections connections;

    public JdbcNodePreferenceStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<PrincipalNodePreference> find(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT tenant_id, principal_id, default_node_id, updated_at
                    FROM principal_node_preferences
                    WHERE tenant_id = ? AND principal_id = ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new PrincipalNodePreference(
                            rows.getString("tenant_id"), rows.getString("principal_id"),
                            rows.getString("default_node_id"),
                            rows.getTimestamp("updated_at").toInstant()));
                }
            }
        });
    }

    @Override
    public void save(PrincipalNodePreference preference) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO principal_node_preferences (
                        tenant_id, principal_id, default_node_id, updated_at)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT (tenant_id, principal_id) DO UPDATE SET
                        default_node_id = EXCLUDED.default_node_id,
                        updated_at = EXCLUDED.updated_at
                    """)) {
                statement.setString(1, preference.tenantId());
                statement.setString(2, preference.principalId());
                statement.setString(3, preference.defaultNodeId());
                statement.setTimestamp(4, Timestamp.from(preference.updatedAt()));
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void delete(String tenantId, String principalId) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    DELETE FROM principal_node_preferences
                    WHERE tenant_id = ? AND principal_id = ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.executeUpdate();
                return null;
            }
        });
    }
}
