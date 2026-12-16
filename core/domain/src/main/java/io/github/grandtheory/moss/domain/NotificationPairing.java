package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 一次性设备配对记录；code 只存 SHA-256 哈希，过期前可重试（DENIED 不消耗 code）。 */
public record NotificationPairing(
        String pairingId,
        String tenantId,
        String principalId,
        String codeHash,
        NotificationPairingStatus status,
        String deviceId,
        Instant createdAt,
        Instant expiresAt,
        Instant completedAt) {

    public NotificationPairing {
        DomainChecks.requireId(pairingId, "pairingId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireText(codeHash, "codeHash");
        DomainChecks.requirePresent(status, "status");
        DomainChecks.requirePresent(createdAt, "createdAt");
        DomainChecks.requirePresent(expiresAt, "expiresAt");
    }

    public NotificationPairing withStatus(
            NotificationPairingStatus next, String nextDeviceId, Instant at) {
        return new NotificationPairing(pairingId, tenantId, principalId, codeHash,
                next, nextDeviceId, createdAt, expiresAt, at);
    }
}
