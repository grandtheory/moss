package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.ConnectionRegistry;
import io.github.grandtheory.moss.network.service.application.port.LiveSessionControl;
import io.github.grandtheory.moss.network.service.domain.AgentConnection;
import io.github.grandtheory.moss.network.service.domain.AgentHealth;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class ConnectionService {
    private final ConnectionRegistry registry;
    private final DirectoryService directory;
    private final GatewayService gateways;
    private final AuditService audit;
    private final LiveSessionControl liveSessions;
    private final Clock clock;

    public ConnectionService(ConnectionRegistry registry, DirectoryService directory,
                              GatewayService gateways, AuditService audit, LiveSessionControl liveSessions,
                              Clock clock) {
        this.registry = registry;
        this.directory = directory;
        this.gateways = gateways;
        this.audit = audit;
        this.liveSessions = liveSessions == null ? LiveSessionControl.NOOP : liveSessions;
        this.clock = clock;
    }

    public boolean gatewayActive(String gatewayId) {
        return gateways.isActive(gatewayId);
    }

    public ConnectionRegistry.Opened open(String agentId, String gatewayId, String protocolVersion) {
        directory.getActive(agentId);
        gateways.getActive(gatewayId);
        Instant now = clock.instant();
        ConnectionRegistry.Opened opened = registry.open(agentId, gatewayId, protocolVersion, now);
        for (AgentConnection previous : opened.superseded()) {
            audit.safeAppend("DISCONNECT", AuditDecision.ACCEPTED, "SUPERSEDED", agentId, agentId,
                    previous.gatewayId(), null, null, "WSS", null, null,
                    Map.of("connectionId", previous.connectionId(), "epoch", previous.epoch(),
                            "priorState", previous.state().name(), "reason", "SUPERSEDED"));
        }
        audit.safeAppend("CONNECT", AuditDecision.ACCEPTED, null, agentId, agentId, gatewayId,
                null, null, "WSS", null, null, Map.of("connectionId", opened.connectionId(), "epoch", opened.epoch()));
        return opened;
    }

    public void close(String agentId, String gatewayId, String connectionId, long epoch, String reason) {
        AgentConnection before = registry.findById(connectionId).orElse(null);
        if (!registry.close(connectionId, epoch, clock.instant(), reason)) {
            return;
        }
        audit.safeAppend("DISCONNECT", AuditDecision.ACCEPTED, reason, agentId, agentId, gatewayId,
                null, null, "WSS", null, null,
                Map.of("connectionId", connectionId, "epoch", epoch, "priorState",
                        before == null ? "UNKNOWN" : before.state().name()));
    }

    public void closeForAgent(String agentId, String reason) {
        var liveRef = liveSessions.closeAgent(agentId, reason);
        if (liveRef.isPresent()) {
            close(agentId, liveRef.get().gatewayId(), liveRef.get().connectionId(), liveRef.get().epoch(), reason);
        } else {
            registry.current(agentId).ifPresent(connection ->
                    close(agentId, connection.gatewayId(), connection.connectionId(), connection.epoch(), reason));
        }
    }

    public void closeForCredential(String agentId, String credentialId, String reason) {
        liveSessions.closeCredential(agentId, credentialId, reason).ifPresent(ref ->
                close(agentId, ref.gatewayId(), ref.connectionId(), ref.epoch(), reason));
    }

    public Optional<AgentConnection> current(String agentId) {
        return registry.current(agentId);
    }

    public boolean isCurrent(String agentId, String connectionId, long epoch) {
        return registry.current(agentId)
                .filter(connection -> connection.connectionId().equals(connectionId)
                        && connection.epoch() == epoch)
                .isPresent();
    }

    public AgentHealth health(String agentId) {
        return liveSessions.isOnline(agentId) ? AgentHealth.ONLINE : AgentHealth.OFFLINE;
    }

    public List<AgentConnection> listByGateway(String gatewayId) {
        return registry.listByGateway(gatewayId);
    }
}
