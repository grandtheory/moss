package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.TenancyAccessException;

/** 渠道身份 → Principal。渠道只提供 provider 与 externalId，这里换成租户内的业务身份。 */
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
     * <p>并发首次进入时以先写入的身份为准：存储层原子地完成“创建 Principal + 绑定身份”，
     * 这里直接返回真正落库的那个，避免返回一个数据库里不存在的 UID。
     */
    public Principal resolveHuman(String tenantId, String provider, String externalId,
                                  String displayName) {
        return principals.findByIdentity(tenantId, provider, externalId).orElseGet(() -> {
            Principal candidate = new Principal(
                    ids.next("p_"), tenantId, PrincipalKind.HUMAN, null,
                    displayName == null || displayName.isBlank() ? externalId : displayName,
                    uids.allocate(), PrincipalStatus.ACTIVE);
            PrincipalIdentity identity = new PrincipalIdentity(
                    tenantId, candidate.principalId(), provider, externalId);
            return principals.saveHumanWithIdentity(candidate, identity);
        });
    }

    /** 在 human Principal 名下创建 agent Principal。 */
    public Principal createAgent(String tenantId, String ownerPrincipalId, String displayName) {
        Principal owner = require(tenantId, ownerPrincipalId);
        if (!owner.human()) {
            throw new TenancyAccessException("Agent 只能挂在 human Principal 名下: " + ownerPrincipalId);
        }
        Principal agent = new Principal(
                ids.next("p_"), tenantId, PrincipalKind.AGENT, ownerPrincipalId,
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
