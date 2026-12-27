package io.github.grandtheory.moss.application;

import java.time.Instant;

import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.TransactionRunner;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.TenancyRules;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/**
 * 一次性把入口解析成完整归属链：
 * {@code Tenant → Principal → Workspace → Agent → Session}。
 *
 * <p>渠道层只提供 tenantId、provider 与认证出来的 externalId，不自己拼路径、
 * 不自己选 Agent。整个解析在一个事务里完成，失败不留半套数据。
 */
public final class TenancyService {

    private final TenantStore tenants;
    private final PrincipalService principals;
    private final WorkspaceService workspaces;
    private final AgentCatalogService agents;
    private final SessionService sessions;
    private final TransactionRunner transactions;

    public TenancyService(TenantStore tenants, PrincipalService principals,
                          WorkspaceService workspaces, AgentCatalogService agents,
                          SessionService sessions, TransactionRunner transactions) {
        this.tenants = tenants;
        this.principals = principals;
        this.workspaces = workspaces;
        this.agents = agents;
        this.sessions = sessions;
        this.transactions = transactions;
    }

    /** 渠道身份进入：首次自动建档，之后复用同一个 Principal。 */
    public TenancyContext enter(String tenantId, String provider,
                                String externalId, String displayName) {
        return transactions.run(() -> {
            Tenant tenant = requireTenant(tenantId);
            return assemble(tenant, principals.resolveHuman(
                    tenantId, provider, externalId, displayName));
        });
    }

    /** 已有 Principal 进入（Agent 身份或已建档的账号）。 */
    public TenancyContext enterAs(String tenantId, String principalId) {
        return transactions.run(() -> {
            Tenant tenant = requireTenant(tenantId);
            return assemble(tenant, principals.require(tenantId, principalId));
        });
    }

    /**
     * 进入指定 Session 的归属上下文；不创建/切换会话。
     *
     * <p>用于 Project Agent 等按 sessionId 定向运行的入口：仍重新校验
     * Tenant/Principal/Workspace/Agent 与 Session scope、可续跑状态。
     */
    public TenancyContext enterSession(String tenantId, String principalId, String sessionId) {
        return transactions.run(() -> {
            Tenant tenant = requireTenant(tenantId);
            PrincipalContext identity = assemblePrincipal(
                    tenant, principals.require(tenantId, principalId));
            Session session = sessions.find(sessionId)
                    .orElseThrow(() -> new TenancyAccessException("Session 不存在: " + sessionId));
            if (!session.scope().equals(scopeOf(identity))) {
                throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
            }
            if (!session.resumable()) {
                throw new TenancyAccessException("Session 已结束: " + sessionId);
            }
            return new TenancyContext(identity.tenant(), identity.principal(),
                    identity.workspace(), identity.agent(), session);
        });
    }

    /**
     * 解析固定的 Principal 归属，不创建 Session。
     *
     * <p>Host 启动时用它 provision Workspace；Session 由 DSH 创建后采纳。
     * 与 {@link #enter} 走同一套 Tenant/Principal/Workspace/Agent 校验。
     */
    public PrincipalContext resolve(String tenantId, String provider,
                                    String externalId, String displayName) {
        return transactions.run(() -> {
            Tenant tenant = requireTenant(tenantId);
            return assemblePrincipal(tenant, principals.resolveHuman(
                    tenantId, provider, externalId, displayName));
        });
    }

    /** 采纳 DSH 已创建的 session id；scope 固定为启动时的 Principal。 */
    public Session adoptSession(PrincipalContext identity, String sessionId) {
        SessionScope scope = scopeOf(identity);
        return transactions.run(() -> sessions.adopt(scope, sessionId, Instant.now()));
    }

    /** 会话的项目归属；分支门禁读这条唯一事实。 */
    public SessionProject sourceProject(PrincipalContext identity, String sessionId) {
        SessionScope scope = scopeOf(identity);
        return transactions.run(() -> sessions.sourceProject(scope, sessionId));
    }

    /** 把 DSH 新建的分支会话挂到源会话所在项目。 */
    public Session linkBranch(PrincipalContext identity,
                              String sourceSessionId, String childSessionId) {
        SessionScope scope = scopeOf(identity);
        return transactions.run(() -> sessions.linkBranch(
                scope, sourceSessionId, childSessionId, Instant.now()));
    }

    /** 重新读取归属链并确认 Tenant/Principal/Workspace/Agent 仍可用；非 turn 操作前调用。 */
    public PrincipalContext requireLiveIdentity(PrincipalContext identity) {
        return transactions.run(() -> {
            requireLiveIdentityFields(identity);
            return identity;
        });
    }

    /** 校验会话属于固定身份且仍可续跑；Turn 授权前调用。 */
    public Session requireAdoptedSession(PrincipalContext identity, String sessionId) {
        return transactions.run(() -> {
            requireLiveIdentityFields(identity);
            Session session = sessions.requireResumable(sessionId);
            if (!session.scope().equals(scopeOf(identity))) {
                throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
            }
            return session;
        });
    }

    /** DSH 释放会话（Host 回收/停机/重启）：置为休眠可续，不是真正结束。 */
    public java.util.Optional<Session> disposeAdoptedSession(
            PrincipalContext identity, String sessionId) {
        return transactions.run(() -> {
            Session session = sessions.find(sessionId).orElse(null);
            if (session == null) {
                return java.util.Optional.<Session>empty();
            }
            if (!session.scope().equals(scopeOf(identity))) {
                throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
            }
            return sessions.markDormant(sessionId);
        });
    }

    /** 显式结束会话；只用于真正终态，不用于 Host dispose。 */
    public void endAdoptedSession(PrincipalContext identity, String sessionId) {
        transactions.run(() -> {
            sessions.find(sessionId).ifPresent(session -> {
                if (!session.scope().equals(scopeOf(identity))) {
                    throw new TenancyAccessException("Session 归属不匹配: " + sessionId);
                }
            });
            sessions.end(sessionId);
            return null;
        });
    }

    /** 该 session 是否属于固定身份（不要求仍可续跑）；用于拒绝审计的归属判断。 */
    public boolean ownsSession(PrincipalContext identity, String sessionId) {
        return transactions.run(() -> sessions.find(sessionId)
                .map(session -> session.scope().equals(scopeOf(identity)))
                .orElse(false));
    }

    /** 属于固定身份的 session 状态；用于区分“会话已结束”和“身份已停用”的拒绝 reason。 */
    public java.util.Optional<io.github.grandtheory.moss.domain.SessionStatus> ownedSessionStatus(
            PrincipalContext identity, String sessionId) {
        return transactions.run(() -> sessions.find(sessionId)
                .filter(session -> session.scope().equals(scopeOf(identity)))
                .map(Session::status));
    }

    /** 授权前重新读取归属链；停用 Principal/Workspace/Agent 或租户必须拒绝。 */
    private void requireLiveIdentityFields(PrincipalContext identity) {
        Tenant tenant = requireTenant(identity.tenant().tenantId());
        Principal principal = principals.require(
                tenant.tenantId(), identity.principal().principalId());
        Workspace workspace = workspaces.requireActive(
                tenant.tenantId(), identity.workspace().workspaceId());
        Agent agent = agents.requireActive(principal, identity.agent().agentId());
        TenancyRules.requireRoutable(tenant, principal, workspace, agent);
    }

    private static SessionScope scopeOf(PrincipalContext identity) {
        return new SessionScope(
                identity.tenant().tenantId(),
                identity.principal().principalId(),
                identity.workspace().workspaceId(),
                identity.agent().agentId());
    }

    private Tenant requireTenant(String tenantId) {
        Tenant tenant = tenants.find(tenantId)
                .orElseThrow(() -> new TenancyAccessException("未知租户: " + tenantId));
        TenancyRules.requireServiceable(tenant);
        return tenant;
    }

    private TenancyContext assemble(Tenant tenant, Principal principal) {
        PrincipalContext resolved = assemblePrincipal(tenant, principal);
        // 先确认归属再建会话：停用的 Principal/Workspace/Agent 不能留下新会话。
        Session session = sessions.resolve(
                resolved.tenant(), resolved.principal(), resolved.workspace(), resolved.agent());
        return new TenancyContext(
                resolved.tenant(), resolved.principal(), resolved.workspace(),
                resolved.agent(), session);
    }

    private PrincipalContext assemblePrincipal(Tenant tenant, Principal principal) {
        // 停用的 Principal 不该再落 Workspace/Agent 行；先拒绝，再 provision。
        if (!principal.active()) {
            throw new TenancyAccessException("Principal 已停用: " + principal.principalId());
        }
        Workspace workspace = workspaces.ensureFor(principal);
        Agent agent = agents.ensureMain(principal);
        TenancyRules.requireRoutable(tenant, principal, workspace, agent);
        return new PrincipalContext(tenant, principal, workspace, agent);
    }
}
