package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;

/** 契约测试与无数据库模式用的 Attention inbox。 */
public final class InMemoryAttentionStore implements AttentionStore {

    private final Map<String, AttentionItem> items = new ConcurrentHashMap<>();

    @Override
    public synchronized AttentionItem create(AttentionItem item) {
        if (item.dedupeKey() != null) {
            Optional<AttentionItem> existing = items.values().stream()
                    .filter(candidate -> candidate.state() == AttentionState.OPEN)
                    .filter(candidate -> candidate.tenantId().equals(item.tenantId()))
                    .filter(candidate -> candidate.principalId().equals(item.principalId()))
                    .filter(candidate -> candidate.producer().equals(item.producer()))
                    .filter(candidate -> candidate.kind().equals(item.kind()))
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
    public List<AttentionItem> list(String tenantId, String principalId, AttentionQuery query) {
        return listPage(tenantId, principalId, query, null, null);
    }

    @Override
    public List<AttentionItem> listPage(String tenantId, String principalId,
                                        AttentionQuery query, Instant beforeCreatedAt,
                                        String beforeId) {
        return items.values().stream()
                .filter(item -> item.tenantId().equals(tenantId))
                .filter(item -> item.principalId().equals(principalId))
                .filter(item -> query.state() == null || item.state() == query.state())
                .filter(item -> query.producer() == null
                        || query.producer().equals(item.producer()))
                .filter(item -> query.kind() == null || query.kind().equals(item.kind()))
                .filter(item -> query.taskId() == null || query.taskId().equals(item.taskId()))
                .filter(item -> query.sessionId() == null
                        || query.sessionId().equals(item.sessionId()))
                .filter(item -> query.expiresBefore() == null
                        || (item.expiresAt() != null
                        && !item.expiresAt().isAfter(query.expiresBefore())))
                .filter(item -> beforeCreatedAt == null
                        || item.createdAt().isBefore(beforeCreatedAt)
                        || (item.createdAt().equals(beforeCreatedAt)
                        && beforeId != null
                        && item.attentionId().compareTo(beforeId) > 0))
                .sorted(Comparator.comparing(AttentionItem::createdAt).reversed()
                        .thenComparing(AttentionItem::attentionId))
                .limit(query.limit())
                .toList();
    }

    @Override
    public void transition(String attentionId, AttentionState to, String by, Instant at) {
        items.compute(attentionId, (id, existing) -> {
            if (existing == null) {
                throw new IllegalStateException("Attention 不存在: " + attentionId);
            }
            return existing.resolve(to, by, at);
        });
    }

    @Override
    public boolean hasOpenAssignment(String assignmentId) {
        return items.values().stream()
                .anyMatch(item -> item.state() == AttentionState.OPEN
                        && assignmentId.equals(item.assignmentId()));
    }
}
