package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;

/** tenants 表的 JDBC 实现。 */
public final class JdbcTenantStore implements TenantStore {

    private final JdbcConnections connections;

    public JdbcTenantStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<Tenant> find(String tenantId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT tenant_id, name, status FROM tenants WHERE tenant_id = ?")) {
                statement.setString(1, tenantId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void ensure(Tenant tenant) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO tenants (tenant_id, name, status)
                    VALUES (?, ?, ?)
                    ON CONFLICT (tenant_id) DO NOTHING
                    """)) {
                statement.setString(1, tenant.tenantId());
                statement.setString(2, tenant.name());
                statement.setString(3, tenant.status().name());
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static Tenant map(ResultSet rows) throws java.sql.SQLException {
        return new Tenant(
                rows.getString("tenant_id"),
                rows.getString("name"),
                TenantStatus.valueOf(rows.getString("status")));
    }
}
