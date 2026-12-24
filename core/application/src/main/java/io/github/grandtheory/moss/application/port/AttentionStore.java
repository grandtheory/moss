package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;

/** Inbox 存储；dedupeKey 由存储层按 OPEN 作用域做幂等。 */
public interface AttentionStore {

    AttentionItem create(AttentionItem item);

    Optional<AttentionItem> find(String attentionId);

    List<AttentionItem> list(String tenantId, String principalId, AttentionQuery query);

    void transition(String attentionId, AttentionState to, String by, Instant at);

    /** 是否有关联该 Assignment 的 OPEN 待处理项；v37 用于派生 WAITING_INPUT。 */
    default boolean hasOpenAssignment(String assignmentId) {
        return false;
    }
}
