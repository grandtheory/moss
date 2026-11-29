package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;

/** workspaces 表的 JDBC 实现。 */
public final class JdbcWorkspaceStore implements WorkspaceStore {

    private static final String COLUMNS =
            "workspace_id, tenant_id, principal_id, relative_path, status";

    private final JdbcConnections connections;

    public JdbcWorkspaceStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<Workspace> findById(String workspaceId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM workspaces WHERE workspace_id = ?")) {
                statement.setString(1, workspaceId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<Workspace> findByPrincipal(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM workspaces WHERE tenant_id = ? AND principal_id = ?")) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void save(Workspace workspace) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO workspaces (
                        workspace_id, tenant_id, principal_id, relative_path, status,
                        created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, now(), now())
                    ON CONFLICT (workspace_id) DO UPDATE SET
                        relative_path = EXCLUDED.relative_path,
                        status = EXCLUDED.status,
                        updated_at = now()
                    WHERE workspaces.tenant_id = EXCLUDED.tenant_id
                      AND workspaces.principal_id = EXCLUDED.principal_id
                    """)) {
                statement.setString(1, workspace.workspaceId());
                statement.setString(2, workspace.tenantId());
                statement.setString(3, workspace.principalId());
                statement.setString(4, workspace.relativePath());
                statement.setString(5, workspace.status().name());
                if (statement.executeUpdate() == 0) {
                    throw new PersistenceException(
                            "workspace_id 已属于其他租户或 Principal: " + workspace.workspaceId());
                }
                return null;
            }
        });
    }

    private static Workspace map(ResultSet rows) throws java.sql.SQLException {
        return new Workspace(
                rows.getString("workspace_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("relative_path"),
                WorkspaceStatus.valueOf(rows.getString("status")));
    }
}
