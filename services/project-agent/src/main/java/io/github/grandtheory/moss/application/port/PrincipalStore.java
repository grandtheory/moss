package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;

/** Principal 与渠道身份的持久化。 */
public interface PrincipalStore {

    Optional<Principal> find(String tenantId, String principalId);

    /** 按渠道身份找 Principal。 */
    Optional<Principal> findByIdentity(String tenantId, String provider, String externalId);

    List<Principal> listByTenant(String tenantId);

    List<PrincipalIdentity> listIdentities(String tenantId, String principalId);

    /**
     * 创建 human Principal 并绑定第一条身份，二者原子。
     *
     * <p>并发首次进入以先写入的身份为准：如果身份已存在，返回它指向的 Principal，
     * 候选 Principal 不落库。
     */
    Principal saveHumanWithIdentity(Principal candidate, PrincipalIdentity identity);

    /**
     * 给已有 Principal 绑定额外身份。
     *
     * <p>同一 Principal 重复绑定幂等；身份已属于另一个 Principal 时抛
     * {@code IdentityAlreadyBoundException}，不静默合并。
     */
    void bindIdentity(PrincipalIdentity identity);

    /** 新增或整行更新；{@code principalId} 全局唯一，跨租户冲突直接拒绝。 */
    void save(Principal principal);
}
