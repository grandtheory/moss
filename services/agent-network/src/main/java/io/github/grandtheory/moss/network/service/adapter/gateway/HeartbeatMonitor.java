package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.ConnectionService;
import java.time.Clock;
import java.time.Instant;

public final class HeartbeatMonitor {
    private final ConnectionHub hub;
    private final ConnectionService connections;
    private final String gatewayId;
    private final long timeoutMs;
    private final Clock clock;

    public HeartbeatMonitor(ConnectionHub hub, ConnectionService connections, String gatewayId,
                            long timeoutMs, Clock clock) {
        this.hub = hub;
        this.connections = connections;
        this.gatewayId = gatewayId;
        this.timeoutMs = timeoutMs;
        this.clock = clock;
    }

    public void sweep() {
        Instant now = clock.instant();
        for (GatewaySession session : hub.sessions()) {
            if (!session.established()) {
                continue;
            }
            if (now.isAfter(session.lastHeartbeatAt().plusMillis(timeoutMs))) {
                String connectionId = session.connectionId();
                long epoch = session.epoch();
                String agentId = session.agentId();
                hub.remove(session);
                session.close(4408, "HEARTBEAT_TIMEOUT");
                try {
                    connections.close(agentId, gatewayId, connectionId, epoch, "HEARTBEAT_TIMEOUT");
                } catch (RuntimeException ignored) {
                    // connection row may already be closed by a concurrent reconnect
                }
            }
        }
    }
}
