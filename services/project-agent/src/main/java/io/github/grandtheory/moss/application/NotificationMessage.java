package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.domain.NotificationEvent;
import io.github.grandtheory.moss.domain.NotificationEventKind;
import io.github.grandtheory.moss.domain.NotificationTargetType;

/** 推给设备的通知载荷；字段名即 SSE JSON 形状。 */
public record NotificationMessage(
        String eventId,
        NotificationEventKind kind,
        String title,
        String body,
        Target target) {

    public record Target(NotificationTargetType type, String sessionId, String taskId) {
    }

    public static NotificationMessage from(NotificationEvent event) {
        return new NotificationMessage(
                event.eventId(),
                event.kind(),
                event.title(),
                event.body(),
                new Target(event.targetType(), event.sessionId(), event.taskId()));
    }
}
