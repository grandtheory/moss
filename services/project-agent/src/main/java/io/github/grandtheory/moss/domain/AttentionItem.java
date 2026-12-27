package io.github.grandtheory.moss.domain;

import java.time.Instant;
import java.util.regex.Pattern;

/**
 * Inbox 中的一条事项；只放 producer 投递的、需要用户决定的事。
 *
 * <p>{@code payload} 与 {@code actions} 是 JSON 文本，domain 不依赖 Jackson。
 * inbox 不解释 {@code kind} / {@code payload}；它们只用于 producer 自己的展示与关闭逻辑。
 */
public record AttentionItem(
        String attentionId,
        String tenantId,
        String principalId,
        String taskId,
        String sessionId,
        String producer,
        String kind,
        AttentionState state,
        String title,
        String body,
        String payload,
        String actions,
        boolean dismissible,
        String dedupeKey,
        Instant expiresAt,
        Instant createdAt,
        Instant updatedAt,
        Instant resolvedAt,
        String resolvedBy,
        String assignmentId) {

    private static final Pattern PRODUCER = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Pattern KIND = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final int TITLE_MAX = 200;
    private static final int BODY_MAX = 4000;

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
        if (assignmentId != null) {
            DomainChecks.requireId(assignmentId, "assignmentId");
        }
        DomainChecks.requireText(producer, "producer");
        if (!PRODUCER.matcher(producer).matches()) {
            throw new IllegalArgumentException("producer 格式不合法: " + producer);
        }
        DomainChecks.requireText(kind, "kind");
        if (!KIND.matcher(kind).matches()) {
            throw new IllegalArgumentException("kind 格式不合法: " + kind);
        }
        DomainChecks.requirePresent(state, "state");
        DomainChecks.requireText(title, "title");
        if (title.length() > TITLE_MAX) {
            throw new IllegalArgumentException("title 超过 " + TITLE_MAX + " 字符");
        }
        if (body != null && body.length() > BODY_MAX) {
            throw new IllegalArgumentException("body 超过 " + BODY_MAX + " 字符");
        }
        DomainChecks.requirePresent(payload, "payload");
        DomainChecks.requirePresent(actions, "actions");
        DomainChecks.requirePresent(createdAt, "createdAt");
        DomainChecks.requirePresent(updatedAt, "updatedAt");
        if (dedupeKey != null && dedupeKey.length() > 200) {
            throw new IllegalArgumentException("dedupeKey 超过 200 字符");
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
                producer, kind, next, title, body, payload, actions, dismissible, dedupeKey,
                expiresAt, createdAt, at, at, by, assignmentId);
    }

    /** 兼容 v37 之前的 18 参调用：无 Assignment 关联。 */
    public AttentionItem(String attentionId, String tenantId, String principalId,
                         String taskId, String sessionId, String producer, String kind,
                         AttentionState state, String title, String body, String payload,
                         String actions, boolean dismissible, String dedupeKey,
                         Instant expiresAt, Instant createdAt, Instant updatedAt,
                         Instant resolvedAt, String resolvedBy) {
        this(attentionId, tenantId, principalId, taskId, sessionId, producer, kind, state,
                title, body, payload, actions, dismissible, dedupeKey, expiresAt, createdAt,
                updatedAt, resolvedAt, resolvedBy, null);
    }
}
