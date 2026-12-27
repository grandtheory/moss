package io.github.grandtheory.moss.harness.memory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;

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
    public synchronized void save(Agent agent) {
        agents.values().stream()
                .filter(other -> other.agentId().equals(agent.agentId()))
                .filter(other -> !other.tenantId().equals(agent.tenantId())
                        || !other.principalId().equals(agent.principalId()))
                .findFirst()
                .ifPresent(other -> {
                    throw new IllegalStateException(
                            "agent_id 已属于其他租户或 Principal: " + agent.agentId());
                });
        if (agent.kind() == AgentKind.MAIN) {
            agents.values().stream()
                    .filter(other -> other.tenantId().equals(agent.tenantId()))
                    .filter(other -> other.principalId().equals(agent.principalId()))
                    .filter(other -> other.kind() == AgentKind.MAIN)
                    .filter(other -> !other.agentId().equals(agent.agentId()))
                    .findFirst()
                    .ifPresent(other -> {
                        throw new IllegalStateException(
                                "Principal 已有 MAIN Agent: " + other.agentId());
                    });
        }
        agents.put(key(agent.tenantId(), agent.agentId()), agent);
    }

    private static String key(String tenantId, String agentId) {
        return tenantId + "/" + agentId;
    }
}
