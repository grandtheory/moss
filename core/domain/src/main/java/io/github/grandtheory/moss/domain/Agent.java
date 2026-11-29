package io.github.grandtheory.moss.domain;

/**
 * Principal 名下的执行配置。Agent 不拥有文件，也不拥有 Session 的最终归属：
 * 它们都挂在 Principal + Workspace 下。
 */
public record Agent(
        String agentId,
        String tenantId,
        String principalId,
        AgentKind kind,
        String displayName,
        AgentStatus status) {

    public Agent {
        DomainChecks.requireText(agentId, "agentId");
        DomainChecks.requireText(tenantId, "tenantId");
        DomainChecks.requireText(principalId, "principalId");
        DomainChecks.requirePresent(kind, "kind");
        DomainChecks.requirePresent(status, "status");
    }

    public boolean active() {
        return status == AgentStatus.ACTIVE;
    }
}
