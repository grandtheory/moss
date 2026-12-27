package io.github.grandtheory.moss.domain;

/**
 * 归属与状态的硬规则。应用层在进入路由、启动 Runtime 之前调用；
 * 这里不做 IO，只判断已经加载出来的对象。
 */
public final class TenancyRules {

    private TenancyRules() {
    }

    /** 租户必须存在且可用。 */
    public static void requireServiceable(Tenant tenant) {
        DomainChecks.requirePresent(tenant, "tenant");
        if (!tenant.active()) {
            throw new TenancyAccessException("租户已停用: " + tenant.tenantId());
        }
    }

    /**
     * 入口的三个条件：同租户、全部 active、Workspace 与 Agent 属于该 Principal。
     *
     * <p>任何一条不满足都拒绝，不能回退到共享目录或默认 Agent。
     */
    public static void requireRoutable(
            Tenant tenant, Principal principal, Workspace workspace, Agent agent) {
        requireServiceable(tenant);
        DomainChecks.requirePresent(principal, "principal");
        DomainChecks.requirePresent(workspace, "workspace");
        DomainChecks.requirePresent(agent, "agent");

        if (!principal.active()) {
            throw new TenancyAccessException("Principal 已停用: " + principal.principalId());
        }
        if (!workspace.active()) {
            throw new TenancyAccessException("Workspace 已停用: " + workspace.workspaceId());
        }
        if (!agent.active()) {
            throw new TenancyAccessException("Agent 已停用: " + agent.agentId());
        }
        if (!principal.tenantId().equals(tenant.tenantId())) {
            throw new TenancyAccessException("Principal 不属于该租户: " + principal.principalId());
        }
        if (!workspace.tenantId().equals(tenant.tenantId())) {
            throw new TenancyAccessException("Workspace 不属于该租户: " + workspace.workspaceId());
        }
        if (!agent.tenantId().equals(tenant.tenantId())) {
            throw new TenancyAccessException("Agent 不属于该租户: " + agent.agentId());
        }
        if (!workspace.principalId().equals(principal.principalId())) {
            throw new TenancyAccessException("Workspace 不属于该 Principal: " + workspace.workspaceId());
        }
        if (!agent.principalId().equals(principal.principalId())) {
            throw new TenancyAccessException("Agent 不属于该 Principal: " + agent.agentId());
        }
    }

    /** Session 的 scope 必须与当前上下文完全一致。 */
    public static void requireSessionScope(
            Session session, Tenant tenant, Principal principal, Workspace workspace, Agent agent) {
        DomainChecks.requirePresent(session, "session");
        SessionScope scope = session.scope();
        if (!scope.tenantId().equals(tenant.tenantId())
                || !scope.principalId().equals(principal.principalId())
                || !scope.workspaceId().equals(workspace.workspaceId())
                || !scope.agentId().equals(agent.agentId())) {
            throw new TenancyAccessException("Session 不属于该上下文: " + session.sessionId());
        }
        if (!session.resumable()) {
            throw new TenancyAccessException("Session 已结束: " + session.sessionId());
        }
    }
}
