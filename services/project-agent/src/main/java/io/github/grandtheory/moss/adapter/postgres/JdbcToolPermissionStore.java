package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Optional;

import io.github.grandtheory.moss.application.toolguard.ToolGrant;
import io.github.grandtheory.moss.application.toolguard.ToolPermissionStore;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;

/** PG 的 Principal 角色/工具授权读取。 */
public final class JdbcToolPermissionStore implements ToolPermissionStore {

    private final JdbcConnections connections;

    public JdbcToolPermissionStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public boolean hasActiveRole(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT 1 FROM principal_roles "
                            + "WHERE tenant_id = ? AND principal_id = ? AND status = 'ACTIVE' "
                            + "LIMIT 1")) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next();
                }
            }
        });
    }

    @Override
    public Optional<ToolGrant> findGrant(String tenantId, String principalId, String tool) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT max_risk FROM principal_tool_grants "
                            + "WHERE tenant_id = ? AND principal_id = ? AND tool = ?")) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, tool);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    return Optional.of(new ToolGrant(ToolRisk.valueOf(rows.getString(1))));
                }
            }
        });
    }

    @Override
    public void grantRole(String tenantId, String principalId, String role) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO principal_roles (tenant_id, principal_id, role, status) "
                            + "VALUES (?, ?, ?, 'ACTIVE') "
                            + "ON CONFLICT (tenant_id, principal_id, role) "
                            + "DO UPDATE SET status = 'ACTIVE'")) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, role);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void grantTool(String tenantId, String principalId, String tool, ToolRisk maxRisk) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO principal_tool_grants "
                            + "(tenant_id, principal_id, tool, max_risk) VALUES (?, ?, ?, ?) "
                            + "ON CONFLICT (tenant_id, principal_id, tool) "
                            + "DO UPDATE SET max_risk = EXCLUDED.max_risk")) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, tool);
                statement.setString(4, maxRisk.name());
                statement.executeUpdate();
                return null;
            }
        });
    }
}
