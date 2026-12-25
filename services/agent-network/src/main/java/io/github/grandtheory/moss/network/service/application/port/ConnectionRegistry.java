package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentConnection;
import io.github.grandtheory.moss.network.service.domain.RouteTarget;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface ConnectionRegistry {
    Opened open(String agentId, String gatewayId, String protocolVersion, Instant now);
    boolean close(String connectionId, long epoch, Instant now, String reason);
    void closeAllForGateway(String gatewayId, Instant now, String reason);

    /** Closes every non-closed connection row; used at Gateway startup for stale presence cleanup. */
    void closeAllActive(Instant now, String reason);

    void markGatewayDraining(String gatewayId, Instant now);
    Optional<AgentConnection> current(String agentId);
    Optional<AgentConnection> findById(String connectionId);
    List<AgentConnection> listByGateway(String gatewayId);

    record Opened(String connectionId, long epoch, Instant connectedAt, List<AgentConnection> superseded) {
        public RouteTarget route() {
            return new RouteTarget(connectionId, epoch);
        }
    }
}
