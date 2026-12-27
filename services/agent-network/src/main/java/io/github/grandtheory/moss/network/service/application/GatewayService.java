package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.ConnectionRegistry;
import io.github.grandtheory.moss.network.service.application.port.GatewayStore;
import io.github.grandtheory.moss.network.service.application.port.LiveSessionControl;
import io.github.grandtheory.moss.network.service.domain.AgentGateway;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.GatewayStatus;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class GatewayService {
    private final GatewayStore store;
    private final ConnectionRegistry connections;
    private final AuditService audit;
    private final LiveSessionControl liveSessions;
    private final Clock clock;

    public GatewayService(GatewayStore store, ConnectionRegistry connections, AuditService audit,
                          LiveSessionControl liveSessions, Clock clock) {
        this.store = store;
        this.connections = connections;
        this.audit = audit;
        this.liveSessions = liveSessions == null ? LiveSessionControl.NOOP : liveSessions;
        this.clock = clock;
    }

    public AgentGateway register(String gatewayId, String protocolVersion, String endpoint,
                                 Map<String, Object> capabilities, Map<String, Object> metadata) {
        Instant now = clock.instant();
        AgentGateway existing = store.find(gatewayId).orElse(null);
        Instant registeredAt = existing == null ? now : existing.registeredAt();
        if (existing != null) {
            // Fence concurrent open() transactions before cleanup: the transaction checks
            // status = ACTIVE FOR SHARE, so first persist a non-active state, then clear stale rows,
            // and only then reactivate the gateway.
            store.update(existing.withStatus(GatewayStatus.OFFLINE, now));
        }
        connections.closeAllForGateway(gatewayId, now, "GATEWAY_RESTART");
        liveSessions.closeGateway(gatewayId, "GATEWAY_RESTART");
        AgentGateway gateway = new AgentGateway(gatewayId, protocolVersion, endpoint, capabilities,
                GatewayStatus.ACTIVE, registeredAt, now, null, metadata);
        if (existing == null) {
            store.save(gateway);
        } else {
            store.update(gateway);
        }
        audit.safeAppend("GATEWAY_REGISTER", AuditDecision.ACCEPTED, null, null, null, gatewayId,
                null, null, "SYSTEM", null, null, Map.of());
        return gateway;
    }

    public void cleanupStaleConnections() {
        connections.closeAllActive(clock.instant(), "GATEWAY_RESTART");
    }

    public AgentGateway updateStatus(String gatewayId, GatewayStatus status) {
        AgentGateway current = store.find(gatewayId)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "gateway not found"));
        AgentGateway updated = current.withStatus(status, clock.instant());
        store.update(updated);
        if (status == GatewayStatus.DRAINING) {
            connections.markGatewayDraining(gatewayId, clock.instant());
        } else if (status == GatewayStatus.OFFLINE) {
            try {
                connections.closeAllForGateway(gatewayId, clock.instant(), "GATEWAY_OFFLINE");
            } finally {
                liveSessions.closeGateway(gatewayId, "GATEWAY_OFFLINE");
            }
        }
        audit.safeAppend("GATEWAY_STATUS", AuditDecision.ACCEPTED, null, null, null, gatewayId,
                null, null, "ADMIN", null, null, Map.of("status", status.name()));
        return updated;
    }

    public boolean isActive(String gatewayId) {
        return store.find(gatewayId)
                .filter(gateway -> gateway.status() == GatewayStatus.ACTIVE && gateway.revokedAt() == null)
                .isPresent();
    }

    public AgentGateway getActive(String gatewayId) {
        return store.find(gatewayId)
                .filter(gateway -> gateway.status() == GatewayStatus.ACTIVE && gateway.revokedAt() == null)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.UNAVAILABLE, "gateway not active"));
    }

    public List<AgentGateway> list() {
        return store.list();
    }
}
