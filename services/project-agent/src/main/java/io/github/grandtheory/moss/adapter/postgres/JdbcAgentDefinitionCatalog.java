package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelSelection;

/** agent_definitions 表；agent 本身仍由 agents 表拥有。 */
public final class JdbcAgentDefinitionCatalog implements AgentDefinitionCatalog {

    private static final String COLUMNS = """
            agent_id, tenant_id, principal_id, provider_id, model_id,
            reasoning_effort, persona_prefix, persona_suffix
            """;

    private final JdbcConnections connections;

    public JdbcAgentDefinitionCatalog(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<AgentDefinition> find(String tenantId, String principalId, String agentId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM agent_definitions "
                            + "WHERE tenant_id = ? AND principal_id = ? AND agent_id = ?")) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, agentId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void save(AgentDefinition definition) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO agent_definitions (
                        agent_id, tenant_id, principal_id, provider_id, model_id,
                        reasoning_effort, persona_prefix, persona_suffix,
                        created_at, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), now())
                    ON CONFLICT (agent_id) DO UPDATE SET
                        provider_id = EXCLUDED.provider_id,
                        model_id = EXCLUDED.model_id,
                        reasoning_effort = EXCLUDED.reasoning_effort,
                        persona_prefix = EXCLUDED.persona_prefix,
                        persona_suffix = EXCLUDED.persona_suffix,
                        updated_at = now()
                    WHERE agent_definitions.tenant_id = EXCLUDED.tenant_id
                      AND agent_definitions.principal_id = EXCLUDED.principal_id
                    """)) {
                statement.setString(1, definition.agentId());
                statement.setString(2, definition.tenantId());
                statement.setString(3, definition.principalId());
                statement.setString(4, definition.defaultModel().providerId());
                statement.setString(5, definition.defaultModel().modelId());
                statement.setString(6, definition.defaultModel().reasoningEffort());
                statement.setString(7, definition.personaPrefix());
                statement.setString(8, definition.personaSuffix());
                if (statement.executeUpdate() == 0) {
                    throw new PersistenceException(
                            "AgentDefinition 不属于该 Agent: " + definition.agentId());
                }
                return null;
            }
        });
    }

    private static AgentDefinition map(ResultSet rows) throws SQLException {
        return new AgentDefinition(
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("agent_id"),
                new ModelSelection(
                        rows.getString("provider_id"),
                        rows.getString("model_id"),
                        rows.getString("reasoning_effort")),
                rows.getString("persona_prefix"),
                rows.getString("persona_suffix"));
    }
}
