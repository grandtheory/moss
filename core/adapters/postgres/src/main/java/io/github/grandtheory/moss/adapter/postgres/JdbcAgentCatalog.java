package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;

/** agents 表的 JDBC 实现。 */
public final class JdbcAgentCatalog implements AgentCatalog {

    private static final String COLUMNS =
            "agent_id, tenant_id, principal_id, kind, display_name, status";

    private final JdbcConnections connections;

    public JdbcAgentCatalog(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<Agent> find(String tenantId, String agentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM agents WHERE tenant_id = ? AND agent_id = ?")) {
                statement.setString(1, tenantId);
                statement.setString(2, agentId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<Agent> listByPrincipal(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT agent_id, tenant_id, principal_id, kind, display_name, status
                    FROM agents WHERE tenant_id = ? AND principal_id = ?
                    ORDER BY agent_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                List<Agent> agents = new ArrayList<>();
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        agents.add(map(rows));
                    }
                }
                return agents;
            }
        });
    }

    @Override
    public void save(Agent agent) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO agents (
                        agent_id, tenant_id, principal_id, kind, display_name, status,
                        created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, now(), now())
                    ON CONFLICT (agent_id) DO UPDATE SET
                        display_name = EXCLUDED.display_name,
                        status = EXCLUDED.status,
                        updated_at = now()
                    WHERE agents.tenant_id = EXCLUDED.tenant_id
                      AND agents.principal_id = EXCLUDED.principal_id
                    """)) {
                statement.setString(1, agent.agentId());
                statement.setString(2, agent.tenantId());
                statement.setString(3, agent.principalId());
                statement.setString(4, agent.kind().name());
                statement.setString(5, agent.displayName());
                statement.setString(6, agent.status().name());
                if (statement.executeUpdate() == 0) {
                    throw new PersistenceException(
                            "agent_id 已属于其他租户或 Principal: " + agent.agentId());
                }
                return null;
            }
        });
    }

    private static Agent map(ResultSet rows) throws SQLException {
        return new Agent(
                rows.getString("agent_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                AgentKind.valueOf(rows.getString("kind")),
                rows.getString("display_name"),
                AgentStatus.valueOf(rows.getString("status")));
    }
}
