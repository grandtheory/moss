package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentCredential;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface CredentialStore {
    void save(AgentCredential credential);

    void update(AgentCredential credential);

    /** Atomically updates last_used_at only when the credential is still usable at usedAt. */
    boolean markUsed(String credentialId, Instant usedAt);

    Optional<AgentCredential> findById(String credentialId);

    Optional<AgentCredential> findByTokenHash(String tokenHash);

    List<AgentCredential> listByAgent(String agentId);
}
