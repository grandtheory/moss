package io.github.grandtheory.moss.network.domain;

import java.util.List;

public record AgentDescriptor(
        String agentId,
        String agentType,
        String displayName,
        String description,
        String protocolVersion,
        String adapterVersion,
        String runtimeVersion,
        String catalogVersion,
        List<Capability> capabilities,
        Visibility visibility,
        AgentHealth health) {

    public AgentDescriptor {
        NetworkChecks.text(agentId, "agentId");
        NetworkChecks.text(agentType, "agentType");
        displayName = displayName == null ? "" : displayName;
        description = description == null ? "" : description;
        protocolVersion = protocolVersion == null ? "v1" : protocolVersion;
        catalogVersion = catalogVersion == null ? "v1" : catalogVersion;
        capabilities = capabilities == null ? List.of() : List.copyOf(capabilities);
        NetworkChecks.present(visibility, "visibility");
        NetworkChecks.present(health, "health");
    }

    public static AgentDescriptor from(AgentInstance instance) {
        return new AgentDescriptor(instance.agentId(), instance.agentType(), instance.displayName(),
                instance.description(), instance.protocolVersion(), instance.adapterVersion(),
                instance.runtimeVersion(), instance.catalogVersion(), instance.capabilities(),
                instance.visibility(), instance.health());
    }
}
