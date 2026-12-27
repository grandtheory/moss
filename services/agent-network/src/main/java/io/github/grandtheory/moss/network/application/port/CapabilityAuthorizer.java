package io.github.grandtheory.moss.network.application.port;

import io.github.grandtheory.moss.network.domain.SubjectContext;
import java.time.Instant;
import java.util.Set;

public interface CapabilityAuthorizer {

    Set<String> effectiveActions(SubjectContext caller, String agentId, Instant now);
}
