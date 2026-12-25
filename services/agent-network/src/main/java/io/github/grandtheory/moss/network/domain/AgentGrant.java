package io.github.grandtheory.moss.network.domain;

import java.time.Instant;
import java.util.Set;

public record AgentGrant(
        String grantId,
        String tenantId,
        String grantorPrincipalId,
        String granteePrincipalId,
        String granteeContextId,
        String agentId,
        Set<String> actions,
        ResourceScope resourceScope,
        Instant expiresAt,
        Instant revokedAt,
        Instant createdAt) {

    public AgentGrant {
        NetworkChecks.text(grantId, "grantId");
        NetworkChecks.text(tenantId, "tenantId");
        NetworkChecks.text(grantorPrincipalId, "grantorPrincipalId");
        NetworkChecks.text(granteePrincipalId, "granteePrincipalId");
        NetworkChecks.text(agentId, "agentId");
        actions = actions == null ? Set.of() : Set.copyOf(actions);
        resourceScope = resourceScope == null ? ResourceScope.empty() : resourceScope;
        createdAt = createdAt == null ? Instant.EPOCH : createdAt;
    }

    public boolean activeAt(Instant now) {
        return revokedAt == null && (expiresAt == null || expiresAt.isAfter(now));
    }

    public boolean matches(String tenantId, String principalId, String contextId) {
        if (!this.tenantId.equals(tenantId) || !granteePrincipalId.equals(principalId)) {
            return false;
        }
        return granteeContextId == null || granteeContextId.equals(contextId);
    }

    public AgentGrant revoke(Instant at) {
        if (revokedAt != null) {
            return this;
        }
        return new AgentGrant(grantId, tenantId, grantorPrincipalId, granteePrincipalId,
                granteeContextId, agentId, actions, resourceScope, expiresAt, at, createdAt);
    }
}
