package io.github.grandtheory.moss.domain;

/**
 * 一条 Session 的归属：租户、Principal、Workspace、Agent。
 *
 * <p>这是所有路由、工具授权与审计的主体；四个字段缺一不可。
 */
public record SessionScope(
        String tenantId,
        String principalId,
        String workspaceId,
        String agentId) {

    public SessionScope {
        DomainChecks.requireText(tenantId, "tenantId");
        DomainChecks.requireText(principalId, "principalId");
        DomainChecks.requireText(workspaceId, "workspaceId");
        DomainChecks.requireText(agentId, "agentId");
    }
}
