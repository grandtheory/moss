package io.github.grandtheory.moss.harness.support;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.domain.Agent;

/** 契约测试用的内存 Agent 表。 */
public final class InMemoryAgentCatalog implements AgentCatalog {

    private final Map<String, Agent> agents = new ConcurrentHashMap<>();

    @Override
    public Optional<Agent> find(String tenantId, String agentId) {
        return Optional.ofNullable(agents.get(key(tenantId, agentId)));
    }

    @Override
    public List<Agent> listByPrincipal(String tenantId, String principalId) {
        return agents.values().stream()
                .filter(agent -> agent.tenantId().equals(tenantId))
                .filter(agent -> agent.principalId().equals(principalId))
                .toList();
    }

    @Override
    public void save(Agent agent) {
        agents.put(key(agent.tenantId(), agent.agentId()), agent);
    }

    private static String key(String tenantId, String agentId) {
        return tenantId + "/" + agentId;
    }
}
