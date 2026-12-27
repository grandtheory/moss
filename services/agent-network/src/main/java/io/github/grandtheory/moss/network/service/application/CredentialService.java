package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.CredentialStore;
import io.github.grandtheory.moss.network.service.domain.AgentCredential;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class CredentialService {
    private static final int CREDENTIAL_LOCK_STRIPES = 64;
    private final CredentialStore store;
    private final DirectoryService directory;
    private final AuditService audit;
    private final Clock clock;
    private final SecureRandom random = new SecureRandom();
    private final Object[] credentialLocks = new Object[CREDENTIAL_LOCK_STRIPES];

    public CredentialService(CredentialStore store, DirectoryService directory, AuditService audit, Clock clock) {
        this.store = store;
        this.directory = directory;
        this.audit = audit;
        this.clock = clock;
        for (int i = 0; i < credentialLocks.length; i++) {
            credentialLocks[i] = new Object();
        }
    }

    private Object lockFor(String agentId) {
        return credentialLocks[Math.floorMod(agentId.hashCode(), credentialLocks.length)];
    }

    public Issued issue(String agentId) {
        return issue(agentId, null);
    }

    public Issued issue(String agentId, Instant expiresAt) {
        synchronized (lockFor(agentId)) {
            return issueLocked(agentId, expiresAt);
        }
    }

    private Issued issueLocked(String agentId, Instant expiresAt) {
        AgentInstance agent = directory.getActive(agentId);
        // Read the clock after directory lookup so slow DB access cannot make a short TTL stale.
        Instant now = clock.instant();
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "expiresAt must be in the future");
        }
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String hash = hash(token);
        AgentCredential credential = new AgentCredential("cred-" + UUID.randomUUID(), agent.agentId(),
                hash, now, expiresAt, null, null);
        store.save(credential);
        audit.safeAppend("CREDENTIAL_ISSUE", AuditDecision.ACCEPTED, null, null, agentId, null,
                null, null, "ADMIN", null, null, Map.of("credentialId", credential.credentialId()));
        return new Issued(credential.credentialId(), token, credential);
    }

    public Authenticated authenticate(String rawToken) {
        if (rawToken == null || rawToken.isBlank()) {
            reject("missing instance credential", null);
        }
        AgentCredential credential = store.findByTokenHash(hash(rawToken))
                .orElse(null);
        if (credential == null) {
            reject("invalid instance credential", null);
        }
        if (!credential.usable(clock.instant())) {
            reject("credential expired or revoked", credential.agentId());
        }
        AgentInstance agent = directory.find(credential.agentId())
                .filter(AgentInstance::active)
                .orElse(null);
        if (agent == null) {
            reject("instance revoked or missing", credential.agentId());
        }
        // Re-read the clock after directory lookup so a slow query cannot let a short-TTL
        // credential slip past expiry, then let the conditional update win any concurrent revoke.
        Instant usedAt = clock.instant();
        if (!credential.usable(usedAt)) {
            reject("credential expired or revoked", credential.agentId());
        }
        if (!store.markUsed(credential.credentialId(), usedAt)) {
            reject("credential expired or revoked", credential.agentId());
        }
        return new Authenticated(agent.agentId(), credential.credentialId());
    }

    public boolean isUsable(String credentialId) {
        AgentCredential credential = store.findById(credentialId).orElse(null);
        if (credential == null) {
            return false;
        }
        if (directory.find(credential.agentId()).filter(AgentInstance::active).isEmpty()) {
            return false;
        }
        return credential.usable(clock.instant());
    }

    private void reject(String reason, String agentId) {
        audit.safeAppend("CREDENTIAL_AUTH", AuditDecision.REJECTED, reason, null, agentId, null,
                null, null, "WSS", null, null, Map.of());
        throw new NetworkException(NetworkErrorCode.UNAUTHORIZED, reason);
    }

    public Issued rotate(String agentId) {
        return rotate(agentId, null);
    }

    public Issued rotate(String agentId, Instant expiresAt) {
        synchronized (lockFor(agentId)) {
            directory.getActive(agentId);
            Instant checkNow = clock.instant();
            if (expiresAt != null && !expiresAt.isAfter(checkNow)) {
                throw new NetworkException(NetworkErrorCode.VALIDATION, "expiresAt must be in the future");
            }
            List<AgentCredential> existing = store.listByAgent(agentId);
            // Issue the replacement first so a failed issuance never leaves the instance without
            // a usable credential; validation uses the actual issuance instant.
            Issued issued = issueLocked(agentId, expiresAt);
            Instant revokeAt = clock.instant();
            for (AgentCredential credential : existing) {
                if (credential.usable(revokeAt)) {
                    AgentCredential revoked = credential.revoked(revokeAt);
                    store.update(revoked);
                    audit.safeAppend("CREDENTIAL_REVOKE", AuditDecision.ACCEPTED, "rotation", null, agentId,
                            null, null, null, "ADMIN", null, null,
                            Map.of("credentialId", revoked.credentialId()));
                }
            }
            return issued;
        }
    }

    public void revoke(String credentialId) {
        AgentCredential credential = store.findById(credentialId)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "credential not found"));
        if (credential.revokedAt() == null) {
            store.update(credential.revoked(clock.instant()));
            audit.safeAppend("CREDENTIAL_REVOKE", AuditDecision.ACCEPTED, null, null, credential.agentId(),
                    null, null, null, "ADMIN", null, null, Map.of("credentialId", credentialId));
        }
    }

    public List<AgentCredential> listByAgent(String agentId) {
        return store.listByAgent(agentId);
    }

    public static String hash(String raw) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(raw.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    public record Issued(String credentialId, String rawToken, AgentCredential credential) {
    }

    public record Authenticated(String agentId, String credentialId) {
    }
}
