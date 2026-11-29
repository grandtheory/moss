package io.github.grandtheory.moss.harness.memory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.domain.Principal;

/** 契约测试用的内存 Principal 表；按 tenant + principalId 覆盖写入。 */
public final class InMemoryPrincipalStore implements PrincipalStore {

    private final Map<String, Principal> principals = new ConcurrentHashMap<>();

    @Override
    public Optional<Principal> find(String tenantId, String principalId) {
        return Optional.ofNullable(principals.get(key(tenantId, principalId)));
    }

    @Override
    public Optional<Principal> findByAccount(String tenantId, String accountId) {
        return principals.values().stream()
                .filter(principal -> principal.tenantId().equals(tenantId))
                .filter(principal -> accountId.equals(principal.accountId()))
                .findFirst();
    }

    @Override
    public List<Principal> listByTenant(String tenantId) {
        return principals.values().stream()
                .filter(principal -> principal.tenantId().equals(tenantId))
                .toList();
    }

    /**
     * 按 {@code (tenantId, accountId)} 唯一：并发首次进入时保留先写入的 Principal，
     * 后来的写入不覆盖、不新增，调用方重读即可拿到同一个身份。
     *
     * <p>整个写入必须原子，否则两个线程都会先查到“不存在”再各自插入。
     */
    @Override
    public synchronized void save(Principal principal) {
        if (principal.human()) {
            Optional<Principal> byAccount = findByAccount(principal.tenantId(), principal.accountId());
            if (byAccount.isPresent()
                    && !byAccount.get().principalId().equals(principal.principalId())) {
                return;
            }
        }
        principals.put(key(principal.tenantId(), principal.principalId()), principal);
    }

    private static String key(String tenantId, String principalId) {
        return tenantId + "/" + principalId;
    }
}
