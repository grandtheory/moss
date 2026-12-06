package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 决策收件箱的一条事项；只放需要用户决定的事，不放消息流。
 *
 * <p>{@code evidence} 与 {@code actions} 是 JSON 文本，domain 不依赖 Jackson。
 */
public record AttentionItem(
        String attentionId,
        String tenantId,
        String principalId,
        String taskId,
        String sessionId,
        AttentionKind kind,
        AttentionState state,
        String title,
        String body,
        String evidence,
        String actions,
        String dedupeKey,
        Instant createdAt,
        Instant updatedAt,
        Instant resolvedAt,
        String resolvedBy) {

    public AttentionItem {
        DomainChecks.requireId(attentionId, "attentionId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        if (taskId != null) {
            DomainChecks.requireId(taskId, "taskId");
        }
        if (sessionId != null) {
            DomainChecks.requireId(sessionId, "sessionId");
        }
        DomainChecks.requirePresent(kind, "kind");
        DomainChecks.requirePresent(state, "state");
        DomainChecks.requireText(title, "title");
        DomainChecks.requirePresent(evidence, "evidence");
        DomainChecks.requirePresent(actions, "actions");
        DomainChecks.requirePresent(createdAt, "createdAt");
        DomainChecks.requirePresent(updatedAt, "updatedAt");
        if (dedupeKey != null) {
            DomainChecks.requireText(dedupeKey, "dedupeKey");
        }
        if (state == AttentionState.OPEN && (resolvedAt != null || resolvedBy != null)) {
            throw new IllegalArgumentException("OPEN Attention 不能有 resolvedAt/resolvedBy");
        }
    }

    public AttentionItem resolve(AttentionState next, String by, Instant at) {
        if (state != AttentionState.OPEN) {
            throw new IllegalStateException("只有 OPEN Attention 可以处理: " + attentionId);
        }
        if (next == AttentionState.OPEN) {
            throw new IllegalArgumentException("resolve 目标不能是 OPEN");
        }
        return new AttentionItem(attentionId, tenantId, principalId, taskId, sessionId,
                kind, next, title, body, evidence, actions, dedupeKey,
                createdAt, at, at, by);
    }
}
