package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 一次性配对码的哈希与有效期；明文只在生成时返回一次。 */
public record NodePairingCode(
        String pairingId,
        String tenantId,
        String principalId,
        String workspaceId,
        String codeHash,
        Instant expiresAt,
        Instant usedAt,
        String usedNodeId,
        Instant createdAt) {

    public NodePairingCode {
        DomainChecks.requireId(pairingId, "pairingId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requireText(codeHash, "codeHash");
        DomainChecks.requirePresent(expiresAt, "expiresAt");
        DomainChecks.requirePresent(createdAt, "createdAt");
        if (usedNodeId != null) {
            DomainChecks.requireId(usedNodeId, "usedNodeId");
        }
    }

    public boolean used() {
        return usedAt != null;
    }

    public boolean usable(Instant now) {
        return !used() && expiresAt.isAfter(now);
    }
}
