package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;

/** 决策收件箱；dedupeKey 由存储层做幂等。 */
public interface AttentionStore {

    AttentionItem create(AttentionItem item);

    Optional<AttentionItem> find(String attentionId);

    List<AttentionItem> listOpen(String tenantId, String principalId);

    void resolve(String attentionId, AttentionState state, String resolvedBy, Instant at);
}
