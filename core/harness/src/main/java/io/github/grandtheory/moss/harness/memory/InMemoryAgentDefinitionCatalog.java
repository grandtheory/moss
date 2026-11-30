package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.domain.AgentDefinition;

/** 契约测试用的内存 AgentDefinition 表；保存前确认 Agent 归属。 */
public final class InMemoryAgentDefinitionCatalog implements AgentDefinitionCatalog {

    private final AgentCatalog agents;
    private final Map<String, AgentDefinition> definitions = new ConcurrentHashMap<>();

    public InMemoryAgentDefinitionCatalog(AgentCatalog agents) {
        this.agents = agents;
    }

    @Override
    public Optional<AgentDefinition> find(String tenantId, String principalId, String agentId) {
        return Optional.ofNullable(definitions.get(key(tenantId, principalId, agentId)));
    }

    @Override
    public synchronized void save(AgentDefinition definition) {
        var agent = agents.find(definition.tenantId(), definition.agentId());
        if (agent.isEmpty()
                || !agent.get().principalId().equals(definition.principalId())) {
            throw new IllegalStateException(
                    "AgentDefinition 不属于该 Agent: " + definition.agentId());
        }
        definitions.put(
                key(definition.tenantId(), definition.principalId(), definition.agentId()),
                definition);
    }

    private static String key(String tenantId, String principalId, String agentId) {
        return tenantId + "/" + principalId + "/" + agentId;
    }
}
