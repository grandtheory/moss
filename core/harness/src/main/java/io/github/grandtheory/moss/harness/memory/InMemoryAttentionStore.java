package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;

/** 契约测试与无数据库模式用的决策收件箱。 */
public final class InMemoryAttentionStore implements AttentionStore {

    private final Map<String, AttentionItem> items = new ConcurrentHashMap<>();

    @Override
    public synchronized AttentionItem create(AttentionItem item) {
        if (item.dedupeKey() != null) {
            Optional<AttentionItem> existing = items.values().stream()
                    .filter(candidate -> candidate.tenantId().equals(item.tenantId()))
                    .filter(candidate -> candidate.principalId().equals(item.principalId()))
                    .filter(candidate -> item.dedupeKey().equals(candidate.dedupeKey()))
                    .findFirst();
            if (existing.isPresent()) {
                return existing.get();
            }
        }
        AttentionItem existing = items.putIfAbsent(item.attentionId(), item);
        if (existing != null) {
            throw new IllegalStateException("Attention 已存在: " + item.attentionId());
        }
        return item;
    }

    @Override
    public Optional<AttentionItem> find(String attentionId) {
        return Optional.ofNullable(items.get(attentionId));
    }

    @Override
    public List<AttentionItem> listOpen(String tenantId, String principalId) {
        return items.values().stream()
                .filter(item -> item.tenantId().equals(tenantId))
                .filter(item -> item.principalId().equals(principalId))
                .filter(item -> item.state() == AttentionState.OPEN)
                .sorted(Comparator.comparing(AttentionItem::createdAt).reversed())
                .toList();
    }

    @Override
    public void resolve(String attentionId, AttentionState state, String resolvedBy, Instant at) {
        items.compute(attentionId, (id, existing) -> {
            if (existing == null) {
                throw new IllegalStateException("Attention 不存在: " + attentionId);
            }
            return existing.resolve(state, resolvedBy, at);
        });
    }
}
