package io.github.grandtheory.moss.network.harness;

import io.github.grandtheory.moss.network.application.port.DelegationTokenPort;
import io.github.grandtheory.moss.network.domain.AgentErrorCode;
import io.github.grandtheory.moss.network.domain.AgentNetworkException;
import io.github.grandtheory.moss.network.domain.DelegationToken;
import io.github.grandtheory.moss.network.domain.ResourceScope;
import io.github.grandtheory.moss.network.domain.SubjectContext;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/** v41 内存参考令牌端口；v42 用 Nimbus JOSE+JWT ES256 实现同一接口。 */
final class InMemoryDelegationTokenPort implements DelegationTokenPort {

    private final Map<String, DelegationToken> issued = new ConcurrentHashMap<>();
    private final Set<String> revoked = ConcurrentHashMap.newKeySet();

    @Override
    public DelegationToken issue(
            SubjectContext caller,
            List<String> actors,
            String audience,
            Set<String> scope,
            ResourceScope resourceScope,
            Instant expiresAt,
            int maxDepth,
            Instant now) {
        DelegationToken token = new DelegationToken(
                "dl-" + UUID.randomUUID(),
                caller.tenantId(),
                caller.subjectId(),
                actors,
                audience,
                scope,
                resourceScope == null ? ResourceScope.empty() : resourceScope,
                expiresAt,
                now,
                maxDepth,
                maxDepth);
        issued.put(token.delegationId(), token);
        return token;
    }

    @Override
    public DelegationToken attenuate(
            DelegationToken parent,
            String actorId,
            String audience,
            Set<String> scope,
            ResourceScope resourceScope,
            Instant expiresAt,
            int maxDepth,
            Instant now) {
        requireActive(parent, now);
        if (parent.depth() <= 0) {
            throw denied();
        }
        Set<String> requested = scope == null ? Set.of() : Set.copyOf(scope);
        if (!parent.scope().containsAll(requested)) {
            throw denied();
        }
        ResourceScope childScope = resourceScope == null ? ResourceScope.empty() : resourceScope;
        if (!childScope.isSubsetOf(parent.resourceScope())) {
            throw denied();
        }
        if (expiresAt == null || expiresAt.isAfter(parent.expiresAt())) {
            throw denied();
        }
        if (maxDepth < 0 || maxDepth > parent.maxDepth()) {
            throw denied();
        }
        if (actorId == null || actorId.isBlank() || !parent.audience().equals(actorId)) {
            throw denied();
        }
        List<String> actors = new java.util.ArrayList<>(parent.actors());
        actors.add(actorId);
        DelegationToken token = new DelegationToken(
                "dl-" + UUID.randomUUID(),
                parent.tenantId(),
                parent.subject(),
                actors,
                audience,
                requested,
                childScope,
                expiresAt,
                now,
                parent.depth() - 1,
                maxDepth);
        issued.put(token.delegationId(), token);
        return token;
    }

    @Override
    public void verify(DelegationToken token, String expectedAudience, Instant now) {
        requireActive(token, now);
        if (!token.audience().equals(expectedAudience)) {
            throw denied();
        }
    }

    @Override
    public void revoke(String delegationId, Instant now) {
        revoked.add(delegationId);
    }

    private void requireActive(DelegationToken token, Instant now) {
        if (token == null) {
            throw denied();
        }
        if (revoked.contains(token.delegationId()) || !token.activeAt(now)) {
            throw denied();
        }
        DelegationToken stored = issued.get(token.delegationId());
        if (stored == null || !stored.equals(token)) {
            throw denied();
        }
    }

    private static AgentNetworkException denied() {
        return new AgentNetworkException(AgentErrorCode.NOT_FOUND, "resource not available");
    }
}
