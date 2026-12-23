package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 一条待/已推送给设备的完成通知事件；sourceKey 在同一 Principal 内幂等。 */
public record NotificationEvent(
        String eventId,
        String tenantId,
        String principalId,
        String sourceKey,
        NotificationEventKind kind,
        String title,
        String body,
        NotificationTargetType targetType,
        String sessionId,
        String taskId,
        Instant createdAt) {

    public NotificationEvent {
        DomainChecks.requireId(eventId, "eventId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireText(sourceKey, "sourceKey");
        DomainChecks.requirePresent(kind, "kind");
        DomainChecks.requireText(title, "title");
        DomainChecks.requireText(body, "body");
        DomainChecks.requirePresent(targetType, "targetType");
        DomainChecks.requirePresent(createdAt, "createdAt");
        if (sessionId != null) {
            DomainChecks.requireId(sessionId, "sessionId");
        }
        if (taskId != null) {
            DomainChecks.requireId(taskId, "taskId");
        }
    }
}
