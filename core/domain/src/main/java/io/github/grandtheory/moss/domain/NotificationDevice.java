package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 一台已绑定到 Principal 的 Android 通知设备；token 只存 SHA-256 哈希。 */
public record NotificationDevice(
        String deviceId,
        String tenantId,
        String principalId,
        String name,
        String tokenHash,
        boolean notificationsEnabled,
        Instant lastSeenAt,
        Instant lastDisconnectedAt,
        Instant createdAt) {

    public NotificationDevice {
        DomainChecks.requireId(deviceId, "deviceId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireText(name, "name");
        DomainChecks.requireText(tokenHash, "tokenHash");
        DomainChecks.requirePresent(createdAt, "createdAt");
    }

    public NotificationDevice withNotificationsEnabled(boolean enabled) {
        return new NotificationDevice(deviceId, tenantId, principalId, name, tokenHash,
                enabled, lastSeenAt, lastDisconnectedAt, createdAt);
    }

    public NotificationDevice connected(Instant at) {
        return new NotificationDevice(deviceId, tenantId, principalId, name, tokenHash,
                true, at, null, createdAt);
    }

    public NotificationDevice disconnected(Instant at) {
        return new NotificationDevice(deviceId, tenantId, principalId, name, tokenHash,
                notificationsEnabled, lastSeenAt, at, createdAt);
    }
}
