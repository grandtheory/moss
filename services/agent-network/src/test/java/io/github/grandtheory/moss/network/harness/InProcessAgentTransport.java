package io.github.grandtheory.moss.network.harness;

import io.github.grandtheory.moss.network.application.port.AgentEndpointControl;
import io.github.grandtheory.moss.network.application.port.AgentTransport;
import io.github.grandtheory.moss.network.domain.AgentErrorCode;
import io.github.grandtheory.moss.network.domain.AgentEvent;
import io.github.grandtheory.moss.network.domain.AgentEventSnapshot;
import io.github.grandtheory.moss.network.domain.AgentNetworkException;
import io.github.grandtheory.moss.network.domain.CommandEnvelope;
import io.github.grandtheory.moss.network.domain.CommandOutcome;
import java.util.List;
import java.util.Map;

/** v41 进程内 Fake Transport；v42 换成真实 WSS 实现。 */
final class InProcessAgentTransport implements AgentTransport {

    private final Map<String, AgentEndpointControl> endpoints;

    InProcessAgentTransport(Map<String, AgentEndpointControl> endpoints) {
        this.endpoints = Map.copyOf(endpoints);
    }

    @Override
    public CommandOutcome send(CommandEnvelope command) {
        AgentEndpointControl endpoint = endpoints.get(command.targetAgentId());
        if (endpoint == null) {
            throw new AgentNetworkException(AgentErrorCode.UNAVAILABLE, "agent endpoint unavailable");
        }
        try {
            return endpoint.execute(command);
        } catch (IllegalArgumentException exception) {
            throw new AgentNetworkException(AgentErrorCode.NOT_FOUND, "resource not available");
        }
    }

    @Override
    public List<AgentEvent> events(String agentId, String streamId, long sinceSeq) {
        AgentEndpointControl endpoint = endpoint(agentId);
        return endpoint.events(streamId, sinceSeq);
    }

    @Override
    public AgentEventSnapshot snapshot(String agentId, String streamId, long sinceSeq) {
        return endpoint(agentId).snapshot(streamId, sinceSeq);
    }

    private AgentEndpointControl endpoint(String agentId) {
        AgentEndpointControl endpoint = endpoints.get(agentId);
        if (endpoint == null) {
            throw new AgentNetworkException(AgentErrorCode.UNAVAILABLE, "agent endpoint unavailable");
        }
        return endpoint;
    }
}
