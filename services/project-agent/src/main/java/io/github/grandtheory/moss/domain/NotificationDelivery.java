package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 某条通知事件向某台设备的投递状态；SKIPPED 不参与补发与 ACK。 */
public record NotificationDelivery(
        String eventId,
        String deviceId,
        NotificationDeliveryState state,
        String reason,
        Instant createdAt,
        Instant sentAt,
        Instant ackedAt) {

    public NotificationDelivery {
        DomainChecks.requireId(eventId, "eventId");
        DomainChecks.requireId(deviceId, "deviceId");
        DomainChecks.requirePresent(state, "state");
        DomainChecks.requirePresent(createdAt, "createdAt");
    }

    public static NotificationDelivery pending(String eventId, String deviceId, Instant at) {
        return new NotificationDelivery(eventId, deviceId,
                NotificationDeliveryState.PENDING, null, at, null, null);
    }

    public static NotificationDelivery skipped(
            String eventId, String deviceId, String reason, Instant at) {
        return new NotificationDelivery(eventId, deviceId,
                NotificationDeliveryState.SKIPPED, reason, at, null, null);
    }
}
