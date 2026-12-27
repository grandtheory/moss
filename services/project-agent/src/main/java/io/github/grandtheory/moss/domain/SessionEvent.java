package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * append-only 的会话事件；{@code eventId} 负责幂等，{@code payload} 是 JSON 文本。
 *
 * <p>DSH JSONL 仍是正文，这里只记产品对账需要的最小事实。
 */
public record SessionEvent(
        long seq,
        String eventId,
        String tenantId,
        String principalId,
        String taskId,
        String sessionId,
        SessionEventType type,
        String payload,
        Instant occurredAt,
        String assignmentId,
        SessionEventSource source,
        String messageId) {

    public SessionEvent {
        if (seq < 0) {
            throw new IllegalArgumentException("seq 不能为负");
        }
        DomainChecks.requireId(eventId, "eventId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        if (taskId != null) {
            DomainChecks.requireId(taskId, "taskId");
        }
        DomainChecks.requireId(sessionId, "sessionId");
        DomainChecks.requirePresent(type, "type");
        DomainChecks.requirePresent(payload, "payload");
        DomainChecks.requirePresent(occurredAt, "occurredAt");
        if (assignmentId != null) {
            DomainChecks.requireId(assignmentId, "assignmentId");
        }
        if (source == null) {
            source = SessionEventSource.SYSTEM;
        }
        if (messageId != null) {
            DomainChecks.requireId(messageId, "messageId");
        }
    }

    /** 兼容 v37 之前的调用：默认无 Assignment 归因、SYSTEM、无消息 id。 */
    public SessionEvent(long seq, String eventId, String tenantId, String principalId,
                        String taskId, String sessionId, SessionEventType type,
                        String payload, Instant occurredAt) {
        this(seq, eventId, tenantId, principalId, taskId, sessionId, type, payload,
                occurredAt, null, SessionEventSource.SYSTEM, null);
    }
}
