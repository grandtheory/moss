package io.github.grandtheory.moss.network.harness;

import io.github.grandtheory.moss.network.application.port.AgentGrantStore;
import io.github.grandtheory.moss.network.domain.AgentGrant;
import io.github.grandtheory.moss.network.domain.AgentNetworkException;
import io.github.grandtheory.moss.network.domain.AgentErrorCode;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

final class InMemoryAgentGrantStore implements AgentGrantStore {

    private final Map<String, AgentGrant> grants = new LinkedHashMap<>();

    @Override
    public void save(AgentGrant grant) {
        grants.put(grant.grantId(), grant);
    }

    @Override
    public Optional<AgentGrant> find(String grantId) {
        return Optional.ofNullable(grants.get(grantId));
    }

    @Override
    public List<AgentGrant> listAll() {
        return List.copyOf(grants.values());
    }

    @Override
    public void revoke(String grantId, Instant at) {
        AgentGrant grant = grants.get(grantId);
        if (grant == null) {
            throw new AgentNetworkException(AgentErrorCode.NOT_FOUND, "grant not found");
        }
        grants.put(grantId, grant.revoke(at));
    }
}
