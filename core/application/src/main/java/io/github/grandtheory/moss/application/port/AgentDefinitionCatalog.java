package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.AgentDefinition;

/** Agent 默认配置的持久化；按归属链读取，不能跨租户/Principal。 */
public interface AgentDefinitionCatalog {

    Optional<AgentDefinition> find(String tenantId, String principalId, String agentId);

    /** 更新已存在的 Agent；不负责创建 Agent 行。 */
    void save(AgentDefinition definition);
}
