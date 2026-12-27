package io.github.grandtheory.moss.harness.memory;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.IdentityAlreadyBoundException;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;

/** 契约测试用的内存 Principal 表；身份映射与 Principal 分开保存。 */
public final class InMemoryPrincipalStore implements PrincipalStore {

    private final Map<String, Principal> principals = new ConcurrentHashMap<>();
    private final Map<IdentityKey, PrincipalIdentity> identities = new ConcurrentHashMap<>();

    @Override
    public Optional<Principal> find(String tenantId, String principalId) {
        return Optional.ofNullable(principals.get(principalId))
                .filter(principal -> principal.tenantId().equals(tenantId));
    }

    @Override
    public Optional<Principal> findByIdentity(String tenantId, String provider, String externalId) {
        PrincipalIdentity identity = identities.get(new IdentityKey(tenantId, provider, externalId));
        if (identity == null) {
            return Optional.empty();
        }
        return find(identity.tenantId(), identity.principalId());
    }

    @Override
    public List<Principal> listByTenant(String tenantId) {
        return principals.values().stream()
                .filter(principal -> principal.tenantId().equals(tenantId))
                .toList();
    }

    @Override
    public List<PrincipalIdentity> listIdentities(String tenantId, String principalId) {
        return identities.values().stream()
                .filter(identity -> identity.tenantId().equals(tenantId))
                .filter(identity -> identity.principalId().equals(principalId))
                .sorted(java.util.Comparator
                        .comparing(PrincipalIdentity::provider)
                        .thenComparing(PrincipalIdentity::externalId))
                .toList();
    }

    /**
     * 身份与 Principal 一起原子写入：并发首次进入时保留先写入的身份，
     * 后来者拿到同一个 Principal。
     */
    @Override
    public synchronized Principal saveHumanWithIdentity(
            Principal candidate, PrincipalIdentity identity) {
        Optional<Principal> existing = findByIdentity(
                identity.tenantId(), identity.provider(), identity.externalId());
        if (existing.isPresent()) {
            return existing.get();
        }
        requireUidFree(candidate);
        requirePrincipalIdFree(candidate);
        principals.put(candidate.principalId(), candidate);
        identities.put(new IdentityKey(
                identity.tenantId(), identity.provider(), identity.externalId()), identity);
        return candidate;
    }

    @Override
    public synchronized void bindIdentity(PrincipalIdentity identity) {
        IdentityKey key = new IdentityKey(
                identity.tenantId(), identity.provider(), identity.externalId());
        PrincipalIdentity existing = identities.get(key);
        if (existing != null) {
            if (!existing.principalId().equals(identity.principalId())) {
                throw new IdentityAlreadyBoundException(
                        "渠道身份已绑定到另一个 Principal: " + identity.provider()
                                + ":" + identity.externalId());
            }
            return;
        }
        Principal owner = principals.get(identity.principalId());
        if (owner == null || !owner.tenantId().equals(identity.tenantId())) {
            throw new IllegalStateException("Principal 不存在: " + identity.principalId());
        }
        identities.put(key, identity);
    }

    @Override
    public synchronized void save(Principal principal) {
        requireUidFree(principal);
        requirePrincipalIdFree(principal);
        principals.put(principal.principalId(), principal);
    }

    private void requirePrincipalIdFree(Principal candidate) {
        Principal existing = principals.get(candidate.principalId());
        if (existing != null && !existing.tenantId().equals(candidate.tenantId())) {
            throw new IllegalStateException(
                    "principalId 已属于其他租户: " + candidate.principalId());
        }
    }

    private void requireUidFree(Principal candidate) {
        principals.values().stream()
                .filter(principal -> principal.osUid() == candidate.osUid())
                .filter(principal -> !principal.principalId().equals(candidate.principalId()))
                .findFirst()
                .ifPresent(principal -> {
                    throw new IllegalStateException("osUid 已被占用: " + candidate.osUid());
                });
    }

    private record IdentityKey(String tenantId, String provider, String externalId) {
    }
}
