package io.github.grandtheory.moss.projectagent.gateway;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import cn.grandtheory.lattice.sdk.model.AgentProfile;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;

/** Builds the Lattice SDK AgentProfile with the v44-compatible hello fields. */
public final class ProjectAgentProfile {

    private ProjectAgentProfile() {
    }

    public static AgentProfile build(ProjectAgentConfig config, InstanceIdentity identity) {
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("domains", "project,session,todo");
        summary.put("project", true);
        summary.put("session", true);
        summary.put("todo", true);
        summary.put("streaming", true);
        summary.put("operations", List.copyOf(ProjectOperationCatalog.names()));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("packageVersion", "0.1.0");
        metadata.put("domains", "project,session,todo");
        return AgentProfile.builder(config.agentId(), ProjectAgentConfig.AGENT_TYPE)
                .runtimeRef(config.runtimeRef())
                .displayName(displayName(config, identity))
                .description(config.description())
                .instructions(config.instructions())
                .protocolVersion("v1")
                .catalogVersion("v1")
                .capabilitySummary(summary)
                .metadata(metadata)
                .build();
    }

    private static String displayName(ProjectAgentConfig config, InstanceIdentity identity) {
        if (config.displayName() != null && !config.displayName().isBlank()) {
            return config.displayName();
        }
        return "Project Agent · " + identity.principalId();
    }
}
