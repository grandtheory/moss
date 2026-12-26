package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.AgentRelationStore;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AgentRelation;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.RelationStatus;
import io.github.grandtheory.moss.network.service.domain.RelationType;
import io.github.grandtheory.moss.network.service.domain.TopologyGraph;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

public final class TopologyService {
    private final DirectoryService directory;
    private final AgentRelationStore relations;
    private final ConnectionService connections;
    private final AuditService audit;
    private final Clock clock;

    public TopologyService(DirectoryService directory, AgentRelationStore relations,
                           ConnectionService connections, AuditService audit, Clock clock) {
        this.directory = directory;
        this.relations = relations;
        this.connections = connections;
        this.audit = audit;
        this.clock = clock;
    }

    public TopologyGraph topology() {
        List<AgentInstance> listed = directory.list().stream()
                .filter(AgentInstance::active)
                .filter(AgentInstance::listed)
                .sorted(Comparator.comparing(AgentInstance::agentId))
                .toList();
        Map<String, AgentInstance> byId = new LinkedHashMap<>();
        List<TopologyGraph.TopologyNode> nodes = new ArrayList<>();
        for (AgentInstance instance : listed) {
            byId.put(instance.agentId(), instance);
            nodes.add(new TopologyGraph.TopologyNode(instance.agentId(), instance.agentType(),
                    instance.runtimeRef(), instance.metadata(), instance.displayName(),
                    connections.health(instance.agentId()).name(), instance.listed(), instance.registeredAt()));
        }
        List<TopologyGraph.TopologyEdge> edges = relations.list().stream()
                .filter(AgentRelation::active)
                .filter(relation -> byId.containsKey(relation.fromAgentId())
                        && byId.containsKey(relation.toAgentId()))
                .sorted(Comparator.comparing(AgentRelation::relationId))
                .map(relation -> {
                    Map<String, Object> attrs = new LinkedHashMap<>(relation.attributes());
                    attrs.putIfAbsent("relationId", relation.relationId());
                    String prefix = relation.relationType() == RelationType.PARENT_OF ? "parent" : "peer";
                    return new TopologyGraph.TopologyEdge(prefix + ":" + relation.relationId(),
                            relation.relationType().name(),
                            relation.fromAgentId(), relation.toAgentId(), attrs);
                })
                .toList();
        return new TopologyGraph(clock.instant(), nodes, edges);
    }

    public List<AgentRelation> relations(String agentId, RelationType type) {
        directory.getActive(agentId);
        return relations.listByAgent(agentId).stream()
                .filter(relation -> relation.status() != RelationStatus.REVOKED)
                .filter(relation -> type == null || relation.relationType() == type)
                .sorted(Comparator.comparing(AgentRelation::relationId))
                .toList();
    }

    public AgentRelation createRelation(RelationType type, String fromAgentId, String toAgentId,
                                        Map<String, Object> attributes) {
        if (type == null) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "relationType required");
        }
        directory.getActive(fromAgentId);
        directory.getActive(toAgentId);
        String from = fromAgentId;
        String to = toAgentId;
        if (type == RelationType.PEER && from.compareTo(to) > 0) {
            String tmp = from;
            from = to;
            to = tmp;
        }
        final String canonicalFrom = from;
        final String canonicalTo = to;
        boolean duplicate = relations.list().stream()
                .filter(relation -> relation.status() != RelationStatus.REVOKED)
                .anyMatch(relation -> relation.relationType() == type
                        && relation.fromAgentId().equals(canonicalFrom)
                        && relation.toAgentId().equals(canonicalTo));
        if (duplicate) {
            throw new NetworkException(NetworkErrorCode.CONFLICT, "relation already exists");
        }
        Instant now = clock.instant();
        AgentRelation relation = new AgentRelation("rel-" + UUID.randomUUID(), type, from, to,
                RelationStatus.ACTIVE, attributes, now, now, null);
        relations.save(relation);
        audit.safeAppend("RELATION_CREATE", AuditDecision.ACCEPTED, null, null, fromAgentId, null,
                null, null, "ADMIN", null, null, Map.of("relationId", relation.relationId()));
        return relation;
    }

    public AgentRelation revokeRelation(String relationId) {
        AgentRelation current = relations.findById(relationId)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "relation not found"));
        if (current.status() == RelationStatus.REVOKED) {
            return current;
        }
        AgentRelation updated = current.withStatus(RelationStatus.REVOKED, clock.instant());
        relations.update(updated);
        audit.safeAppend("RELATION_REVOKE", AuditDecision.ACCEPTED, null, null, updated.fromAgentId(),
                null, null, null, "ADMIN", null, null, Map.of("relationId", relationId));
        return updated;
    }
}
