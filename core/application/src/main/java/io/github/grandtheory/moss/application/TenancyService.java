package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.TenancyRules;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/**
 * 一次性把入口解析成完整归属链：
 * {@code Tenant → Principal → Workspace → Agent → Session}。
 *
 * <p>渠道层只提供 tenantId 与认证出来的 accountId，不自己拼路径、不自己选 Agent。
 */
public final class TenancyService {

    private final TenantStore tenants;
    private final PrincipalService principals;
    private final WorkspaceService workspaces;
    private final AgentCatalogService agents;
    private final SessionService sessions;

    public TenancyService(TenantStore tenants, PrincipalService principals,
                          WorkspaceService workspaces, AgentCatalogService agents,
                          SessionService sessions) {
        this.tenants = tenants;
        this.principals = principals;
        this.workspaces = workspaces;
        this.agents = agents;
        this.sessions = sessions;
    }

    /** 账号进入：首次自动建档，之后复用同一个 Principal。 */
    public TenancyContext enter(String tenantId, String accountId, String displayName) {
        Tenant tenant = requireTenant(tenantId);
        return assemble(tenant, principals.resolveHuman(tenantId, accountId, displayName));
    }

    /** 已有 Principal 进入（Agent 身份或已建档的账号）。 */
    public TenancyContext enterAs(String tenantId, String principalId) {
        Tenant tenant = requireTenant(tenantId);
        return assemble(tenant, principals.require(tenantId, principalId));
    }

    private Tenant requireTenant(String tenantId) {
        Tenant tenant = tenants.find(tenantId)
                .orElseThrow(() -> new TenancyAccessException("未知租户: " + tenantId));
        TenancyRules.requireServiceable(tenant);
        return tenant;
    }

    private TenancyContext assemble(Tenant tenant, Principal principal) {
        // 停用的 Principal 不该再落 Workspace/Agent 行；先拒绝，再 provision。
        if (!principal.active()) {
            throw new TenancyAccessException("Principal 已停用: " + principal.principalId());
        }
        Workspace workspace = workspaces.ensureFor(principal);
        Agent agent = agents.ensureMain(principal);
        // 先确认归属再建会话：停用的 Principal/Workspace/Agent 不能留下新会话。
        TenancyRules.requireRoutable(tenant, principal, workspace, agent);
        Session session = sessions.resolve(tenant, principal, workspace, agent);
        return new TenancyContext(tenant, principal, workspace, agent, session);
    }
}
