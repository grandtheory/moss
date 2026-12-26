package io.github.grandtheory.moss.network.domain;

import java.time.Instant;
import java.util.List;
import java.util.Set;

public record DelegationToken(
        String delegationId,
        String tenantId,
        String subject,
        List<String> actors,
        String audience,
        Set<String> scope,
        ResourceScope resourceScope,
        Instant expiresAt,
        Instant issuedAt,
        int depth,
        int maxDepth) {

    public DelegationToken {
        NetworkChecks.text(delegationId, "delegationId");
        NetworkChecks.text(tenantId, "tenantId");
        NetworkChecks.text(subject, "subject");
        actors = actors == null ? List.of() : List.copyOf(actors);
        NetworkChecks.text(audience, "audience");
        scope = scope == null ? Set.of() : Set.copyOf(scope);
        resourceScope = resourceScope == null ? ResourceScope.empty() : resourceScope;
        NetworkChecks.present(expiresAt, "expiresAt");
        issuedAt = issuedAt == null ? Instant.EPOCH : issuedAt;
        if (depth < 0 || maxDepth < 0 || depth > maxDepth) {
            throw new IllegalArgumentException("depth/maxDepth 非法");
        }
    }

    public boolean activeAt(Instant now) {
        return expiresAt.isAfter(now);
    }

    public AuthContext toAuthContext() {
        return new AuthContext(tenantId, subject, actors, audience, scope, resourceScope,
                expiresAt, issuedAt, depth, maxDepth, delegationId);
    }
}
