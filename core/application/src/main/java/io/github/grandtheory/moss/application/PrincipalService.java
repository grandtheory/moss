package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.TenancyAccessException;

/** 账号 → Principal。渠道认证只提供 accountId，这里换成租户内的业务身份。 */
public final class PrincipalService {

    private final PrincipalStore principals;
    private final IdGenerator ids;
    private final UidAllocator uids;

    public PrincipalService(PrincipalStore principals, IdGenerator ids, UidAllocator uids) {
        this.principals = principals;
        this.ids = ids;
        this.uids = uids;
    }

    /**
     * 找到或创建 human Principal。
     *
     * <p>并发首次进入时以先写入的为准：存储层保证 {@code (tenantId, accountId)} 唯一，
     * 这里保存后重新读取，避免返回一个数据库里不存在的 UID。
     */
    public Principal resolveHuman(String tenantId, String accountId, String displayName) {
        return principals.findByAccount(tenantId, accountId).orElseGet(() -> {
            Principal created = new Principal(
                    ids.next("p_"), tenantId, PrincipalKind.HUMAN, accountId, null,
                    displayName == null ? accountId : displayName,
                    uids.allocate(), PrincipalStatus.ACTIVE);
            principals.save(created);
            return principals.findByAccount(tenantId, accountId)
                    .orElseThrow(() -> new IllegalStateException(
                            "保存后未能读回 Principal: " + created.principalId()));
        });
    }

    /** 在 human Principal 名下创建 agent Principal。 */
    public Principal createAgent(String tenantId, String ownerPrincipalId, String displayName) {
        Principal owner = require(tenantId, ownerPrincipalId);
        if (!owner.human()) {
            throw new TenancyAccessException("Agent 只能挂在 human Principal 名下: " + ownerPrincipalId);
        }
        Principal agent = new Principal(
                ids.next("p_"), tenantId, PrincipalKind.AGENT, null, ownerPrincipalId,
                displayName == null ? ownerPrincipalId : displayName,
                uids.allocate(), PrincipalStatus.ACTIVE);
        principals.save(agent);
        return agent;
    }

    /** 读取可用 Principal；不存在或已停用都按越权处理。 */
    public Principal require(String tenantId, String principalId) {
        return principals.find(tenantId, principalId)
                .filter(Principal::active)
                .orElseThrow(() -> new TenancyAccessException(
                        "Principal 不存在或已停用: " + principalId));
    }
}
