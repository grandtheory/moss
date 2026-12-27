package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;

public record AgentCredential(
        String credentialId,
        String agentId,
        String tokenHash,
        Instant issuedAt,
        Instant expiresAt,
        Instant revokedAt,
        Instant lastUsedAt) {

    public AgentCredential {
        credentialId = Checks.text(credentialId, "credentialId");
        agentId = Checks.text(agentId, "agentId");
        tokenHash = Checks.text(tokenHash, "tokenHash");
        issuedAt = issuedAt == null ? Instant.EPOCH : issuedAt;
    }

    public boolean usable(Instant now) {
        return revokedAt == null && (expiresAt == null || now.isBefore(expiresAt));
    }

    public AgentCredential revoked(Instant at) {
        return new AgentCredential(credentialId, agentId, tokenHash, issuedAt, expiresAt, at, lastUsedAt);
    }

    public AgentCredential usedAt(Instant at) {
        return new AgentCredential(credentialId, agentId, tokenHash, issuedAt, expiresAt, revokedAt, at);
    }
}
