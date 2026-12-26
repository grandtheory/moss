package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface AgentDirectory {
    void register(AgentInstance instance);

    /** Updates profile/metadata/listed for an active instance; never overwrites revoked_at. */
    void update(AgentInstance instance);

    /** Marks an instance revoked atomically. */
    void revoke(String agentId, Instant revokedAt);

    /** Updates profile/metadata columns provided (null preserves current) for an active instance. */
    void updateHello(String agentId, String agentType, String runtimeRef, String displayName,
                     String description, String instructions,
                     String protocolVersion, String catalogVersion, Map<String, Object> capabilitySummary,
                     Map<String, Object> metadata, Instant updatedAt);

    void setListed(String agentId, boolean listed, Instant updatedAt);

    Optional<AgentInstance> find(String agentId);

    List<AgentInstance> list();
}
