package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

public record AgentInstance(
        String agentId,
        String agentType,
        String runtimeRef,
        String displayName,
        String description,
        String instructions,
        String protocolVersion,
        String catalogVersion,
        Map<String, Object> capabilitySummary,
        boolean listed,
        Instant registeredAt,
        Instant updatedAt,
        Instant revokedAt,
        Map<String, Object> metadata) {

    public AgentInstance {
        agentId = Checks.text(agentId, "agentId");
        agentType = Checks.optional(agentType, "agentType");
        runtimeRef = Checks.optional(runtimeRef, "runtimeRef");
        displayName = Checks.optional(displayName, "displayName");
        description = description == null || description.isBlank() ? null : description;
        instructions = instructions == null || instructions.isBlank() ? null : instructions;
        protocolVersion = protocolVersion == null || protocolVersion.isBlank() ? "v1" : protocolVersion;
        catalogVersion = catalogVersion == null || catalogVersion.isBlank() ? "v1" : catalogVersion;
        capabilitySummary = Checks.immutableMap(capabilitySummary);
        metadata = Checks.immutableMap(metadata);
        registeredAt = registeredAt == null ? Instant.EPOCH : registeredAt;
        updatedAt = updatedAt == null ? registeredAt : updatedAt;
    }

    public AgentInstance(String agentId, String agentType, String runtimeRef, String displayName,
                         String protocolVersion, String catalogVersion,
                         Map<String, Object> capabilitySummary, boolean listed,
                         Instant registeredAt, Instant updatedAt, Instant revokedAt,
                         Map<String, Object> metadata) {
        this(agentId, agentType, runtimeRef, displayName, null, null, protocolVersion, catalogVersion,
                capabilitySummary, listed, registeredAt, updatedAt, revokedAt, metadata);
    }

    public boolean active() {
        return revokedAt == null;
    }

    public AgentInstance withProfile(String nextAgentType, String nextRuntimeRef, String nextDisplayName,
                                     String nextProtocolVersion, String nextCatalogVersion,
                                     Map<String, Object> nextCapabilities, Instant at) {
        return new AgentInstance(agentId, nextAgentType == null ? agentType : nextAgentType,
                nextRuntimeRef == null ? runtimeRef : nextRuntimeRef,
                nextDisplayName == null ? displayName : nextDisplayName,
                description, instructions,
                nextProtocolVersion == null ? protocolVersion : nextProtocolVersion,
                nextCatalogVersion == null ? catalogVersion : nextCatalogVersion,
                nextCapabilities == null ? capabilitySummary : nextCapabilities,
                listed, registeredAt, at, revokedAt, metadata);
    }

    public AgentInstance withMetadata(Map<String, Object> nextMetadata, Instant at) {
        return new AgentInstance(agentId, agentType, runtimeRef, displayName, description, instructions,
                protocolVersion, catalogVersion, capabilitySummary, listed, registeredAt, at, revokedAt, nextMetadata);
    }

    public AgentInstance withListed(boolean nextListed, Instant at) {
        return new AgentInstance(agentId, agentType, runtimeRef, displayName, description, instructions,
                protocolVersion, catalogVersion, capabilitySummary, nextListed, registeredAt, at, revokedAt, metadata);
    }

    public AgentInstance revoked(Instant at) {
        return new AgentInstance(agentId, agentType, runtimeRef, displayName, description, instructions,
                protocolVersion, catalogVersion, capabilitySummary, listed, registeredAt, at, at, metadata);
    }
}
