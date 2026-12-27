package io.github.grandtheory.moss.network.domain;

import java.time.Instant;
import java.util.List;
import java.util.Set;

/** 委托令牌载荷；tenant/subject 由认证上下文派生，不信任帧内 from。 */
public record AuthContext(
        String tenantId,
        String subject,
        List<String> actors,
        String audience,
        Set<String> scope,
        ResourceScope resourceScope,
        Instant expiresAt,
        Instant issuedAt,
        int depth,
        int maxDepth,
        String delegationId) {

    public AuthContext {
        NetworkChecks.text(tenantId, "tenantId");
        NetworkChecks.text(subject, "subject");
        actors = actors == null ? List.of() : List.copyOf(actors);
        NetworkChecks.text(audience, "audience");
        scope = scope == null ? Set.of() : Set.copyOf(scope);
        resourceScope = resourceScope == null ? ResourceScope.empty() : resourceScope;
        NetworkChecks.present(expiresAt, "expiresAt");
        issuedAt = issuedAt == null ? Instant.EPOCH : issuedAt;
        NetworkChecks.text(delegationId, "delegationId");
        if (depth < 0 || maxDepth < 0 || depth > maxDepth) {
            throw new IllegalArgumentException("depth/maxDepth 非法");
        }
    }
}
