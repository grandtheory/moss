package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Agent;

/** Principal 名下 Agent 的持久化。 */
public interface AgentCatalog {

    Optional<Agent> find(String tenantId, String agentId);

    List<Agent> listByPrincipal(String tenantId, String principalId);

    /** 新增或整行更新；{@code agentId} 在租户内唯一。 */
    void save(Agent agent);
}
