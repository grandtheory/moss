package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;

public record AgentConnection(
        String connectionId,
        String agentId,
        String gatewayId,
        long epoch,
        ConnectionState state,
        String protocolVersion,
        Instant connectedAt,
        Instant disconnectedAt,
        String closeReason) {

    public AgentConnection {
        connectionId = Checks.text(connectionId, "connectionId");
        agentId = Checks.text(agentId, "agentId");
        gatewayId = Checks.text(gatewayId, "gatewayId");
        if (epoch <= 0) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "epoch must be positive");
        }
        state = Checks.present(state, "state");
        connectedAt = connectedAt == null ? Instant.EPOCH : connectedAt;
    }

    public boolean connected() {
        return state == ConnectionState.CONNECTED;
    }

    public AgentConnection closed(Instant at, String reason) {
        return new AgentConnection(connectionId, agentId, gatewayId, epoch, ConnectionState.CLOSED,
                protocolVersion, connectedAt, at, reason);
    }
}
