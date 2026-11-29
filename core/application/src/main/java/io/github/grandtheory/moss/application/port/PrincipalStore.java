package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Principal;

/** Principal 持久化。 */
public interface PrincipalStore {

    Optional<Principal> find(String tenantId, String principalId);

    Optional<Principal> findByAccount(String tenantId, String accountId);

    List<Principal> listByTenant(String tenantId);

    /**
     * 新增或整行更新。
     *
     * <p>实现必须保证 {@code (tenantId, accountId)} 与 {@code principalId} 唯一：
     * 两个渠道同时为同一账号建档时，只能留下一个 Principal。
     */
    void save(Principal principal);
}
