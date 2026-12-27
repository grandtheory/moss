package io.github.grandtheory.moss.application.port;

import java.time.Instant;

import io.github.grandtheory.moss.domain.AttentionState;

/** inbox 列表查询；state 为 null 表示所有状态，expiresBefore 为 null 表示不按到期过滤。 */
public record AttentionQuery(
        AttentionState state,
        String producer,
        String kind,
        String taskId,
        String sessionId,
        int limit,
        Instant expiresBefore) {

    public AttentionQuery {
        if (limit < 1 || limit > 500) {
            throw new IllegalArgumentException("limit 必须在 1..500");
        }
    }

    public AttentionQuery(AttentionState state, String producer, String kind,
                          String taskId, String sessionId, int limit) {
        this(state, producer, kind, taskId, sessionId, limit, null);
    }

    public static AttentionQuery open(int limit) {
        return new AttentionQuery(AttentionState.OPEN, null, null, null, null, limit);
    }

    public static AttentionQuery expired(Instant now, int limit) {
        return new AttentionQuery(AttentionState.OPEN, null, null, null, null, limit, now);
    }
}
