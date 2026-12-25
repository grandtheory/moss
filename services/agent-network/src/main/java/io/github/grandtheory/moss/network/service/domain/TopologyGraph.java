package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.List;
import java.util.Map;

public record TopologyGraph(Instant generatedAt, List<TopologyNode> nodes, List<TopologyEdge> edges) {
    public record TopologyNode(
            String agentId,
            String agentType,
            String runtimeRef,
            Map<String, Object> metadata,
            String displayName,
            String health,
            boolean listed,
            Instant registeredAt) {
        public TopologyNode {
            metadata = Checks.immutableMap(metadata);
        }
    }

    public record TopologyEdge(
            String edgeId,
            String edgeType,
            String fromAgentId,
            String toAgentId,
            Map<String, Object> attributes) {
        public TopologyEdge {
            attributes = Checks.immutableMap(attributes);
        }
    }
}
