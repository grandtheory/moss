package io.github.grandtheory.moss.harness.memory;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AttentionPolicyStore;
import io.github.grandtheory.moss.domain.AttentionPolicy;

/** 契约测试与无数据库模式用的 Attention 策略表。 */
public final class InMemoryAttentionPolicyStore implements AttentionPolicyStore {

    private final Map<String, AttentionPolicy> policies = new ConcurrentHashMap<>();

    @Override
    public List<AttentionPolicy> list(String tenantId, String principalId) {
        String prefix = scope(tenantId, principalId);
        return policies.entrySet().stream()
                .filter(entry -> entry.getKey().startsWith(prefix))
                .map(Map.Entry::getValue)
                .toList();
    }

    @Override
    public boolean insertIfAbsent(String tenantId, String principalId, AttentionPolicy policy) {
        return policies.putIfAbsent(key(tenantId, principalId, policy), policy) == null;
    }

    @Override
    public void save(String tenantId, String principalId, AttentionPolicy policy) {
        policies.put(key(tenantId, principalId, policy), policy);
    }

    private static String scope(String tenantId, String principalId) {
        return tenantId + "\u0000" + principalId + "\u0000";
    }

    private static String key(String tenantId, String principalId, AttentionPolicy policy) {
        return scope(tenantId, principalId) + policy.producer() + "\u0000" + policy.kind();
    }
}
