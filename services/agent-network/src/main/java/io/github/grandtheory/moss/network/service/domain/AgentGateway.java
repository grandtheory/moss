package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public record AgentGateway(
        String gatewayId,
        String protocolVersion,
        String endpoint,
        Map<String, Object> capabilities,
        GatewayStatus status,
        Instant registeredAt,
        Instant updatedAt,
        Instant revokedAt,
        Map<String, Object> metadata) {

    public AgentGateway {
        gatewayId = Checks.text(gatewayId, "gatewayId");
        protocolVersion = protocolVersion == null || protocolVersion.isBlank() ? "v1" : protocolVersion;
        endpoint = Checks.optional(endpoint, "endpoint");
        capabilities = Checks.immutableMap(capabilities);
        status = status == null ? GatewayStatus.ACTIVE : status;
        registeredAt = registeredAt == null ? Instant.EPOCH : registeredAt;
        updatedAt = updatedAt == null ? registeredAt : updatedAt;
        metadata = Checks.immutableMap(metadata);
    }

    public AgentGateway withStatus(GatewayStatus next, Instant at) {
        return new AgentGateway(gatewayId, protocolVersion, endpoint, capabilities, next,
                registeredAt, at, revokedAt, metadata);
    }
}
