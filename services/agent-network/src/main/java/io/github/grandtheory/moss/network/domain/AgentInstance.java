package io.github.grandtheory.moss.network.domain;

import java.time.Instant;
import java.util.List;

public record AgentInstance(
        String agentId,
        String agentType,
        String instanceId,
        String tenantId,
        String ownerPrincipalId,
        String nodeId,
        String runtimeRef,
        String displayName,
        String description,
        String protocolVersion,
        String adapterVersion,
        String runtimeVersion,
        String catalogVersion,
        List<Capability> capabilities,
        String dataScope,
        Visibility visibility,
        AgentHealth health,
        Instant registeredAt,
        Instant updatedAt,
        Instant revokedAt) {

    public AgentInstance {
        NetworkChecks.text(agentId, "agentId");
        NetworkChecks.text(agentType, "agentType");
        NetworkChecks.text(instanceId, "instanceId");
        NetworkChecks.text(tenantId, "tenantId");
        NetworkChecks.text(ownerPrincipalId, "ownerPrincipalId");
        displayName = displayName == null ? "" : displayName;
        description = description == null ? "" : description;
        protocolVersion = protocolVersion == null ? "v1" : protocolVersion;
        catalogVersion = catalogVersion == null ? "v1" : catalogVersion;
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        NetworkChecks.present(visibility, "visibility");
        NetworkChecks.present(health, "health");
        registeredAt = registeredAt == null ? Instant.EPOCH : registeredAt;
        updatedAt = updatedAt == null ? registeredAt : updatedAt;
    }

    public AgentDescriptor descriptor() {
        return AgentDescriptor.from(this);
    }

    public AgentInstance withHealth(AgentHealth next, Instant at) {
        return new AgentInstance(agentId, agentType, instanceId, tenantId, ownerPrincipalId,
                nodeId, runtimeRef, displayName, description, protocolVersion, adapterVersion,
                runtimeVersion, catalogVersion, capabilities, dataScope, visibility, next,
                registeredAt, at, revokedAt);
    }

    public boolean active() {
        return revokedAt == null;
    }
}
