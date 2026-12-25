package io.github.grandtheory.moss.network.service.adapter.http;

import io.github.grandtheory.moss.network.service.application.ConnectionService;
import io.github.grandtheory.moss.network.service.application.DirectoryService;
import io.github.grandtheory.moss.network.service.application.TopologyService;
import io.github.grandtheory.moss.network.service.application.port.CallerAuthenticator;
import io.github.grandtheory.moss.network.service.application.port.OperationCatalogGateway;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AgentRelation;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.OperationDescriptor;
import io.github.grandtheory.moss.network.service.domain.RelationType;
import io.github.grandtheory.moss.network.service.domain.TopologyGraph;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1")
public class AgentDirectoryController {
    private final DirectoryService directory;
    private final ConnectionService connections;
    private final TopologyService topology;
    private final CallerAuthenticator callers;
    private final OperationCatalogGateway operationCatalog;

    public AgentDirectoryController(DirectoryService directory, ConnectionService connections,
                                    TopologyService topology, CallerAuthenticator callers,
                                    OperationCatalogGateway operationCatalog) {
        this.directory = directory;
        this.connections = connections;
        this.topology = topology;
        this.callers = callers;
        this.operationCatalog = operationCatalog;
    }

    @GetMapping("/agents")
    public ApiModels.AgentPage agents(
            @RequestParam(required = false) String agentType,
            @RequestParam(required = false) String capability,
            @RequestParam(required = false) String health,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Long limit,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        int pageSize = limit == null ? 50 : (int) Math.max(1L, Math.min(limit, 200L));
        List<AgentInstance> instances = directory.listListed(agentType, capability).stream()
                .filter(instance -> health == null || health.isBlank()
                        || connections.health(instance.agentId()).name().equalsIgnoreCase(health))
                .sorted(Comparator.comparing(AgentInstance::agentId))
                .toList();
        List<AgentInstance> afterCursor = cursor == null || cursor.isBlank() ? instances
                : instances.stream().filter(instance -> instance.agentId().compareTo(cursor) > 0).toList();
        List<AgentInstance> page = afterCursor.size() > pageSize ? afterCursor.subList(0, pageSize) : afterCursor;
        String nextCursor = afterCursor.size() > pageSize ? page.get(page.size() - 1).agentId() : null;
        List<ApiModels.AgentDescriptor> items = page.stream()
                .map(instance -> ApiMapper.descriptor(instance, connections, false))
                .toList();
        return new ApiModels.AgentPage(items, nextCursor);
    }

    @GetMapping("/agents/{agentId}")
    public ApiModels.AgentDescriptor agent(
            @PathVariable String agentId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        return ApiMapper.descriptor(directory.get(agentId), connections);
    }

    @GetMapping("/agents/{agentId}/help")
    public Object help(
            @PathVariable String agentId,
            @RequestParam(required = false) String operation,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        String sourceRef = callers.authenticate(authorization, explicitSourceRef);
        directory.getActive(agentId);
        List<OperationDescriptor> catalog = operationCatalog.fetch(agentId, Duration.ofSeconds(5), sourceRef);
        if (operation != null && !operation.isBlank()) {
            return catalog.stream().filter(item -> item.name().equals(operation)).findFirst()
                    .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "operation not found"));
        }
        return catalog.stream().map(ApiMapper::operationSummary).toList();
    }

    @GetMapping("/agents/{agentId}/relations")
    public List<AgentRelation> relations(
            @PathVariable String agentId,
            @RequestParam(required = false) String relationType,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        RelationType type = parseRelationType(relationType);
        return topology.relations(agentId, type);
    }

    @GetMapping("/topology")
    public TopologyGraph topology(
            @RequestParam(required = false) String agentType,
            @RequestParam(required = false) String health,
            @RequestParam(required = false) String agentId,
            @RequestHeader(value = HttpHeaders.AUTHORIZATION, required = false) String authorization,
            @RequestHeader(value = "X-Source-Ref", required = false) String explicitSourceRef) {
        callers.authenticate(authorization, explicitSourceRef);
        TopologyGraph graph = topology.topology();
        List<TopologyGraph.TopologyNode> nodes = graph.nodes().stream()
                .filter(node -> agentType == null || agentType.isBlank() || agentType.equals(node.agentType()))
                .filter(node -> health == null || health.isBlank() || health.equalsIgnoreCase(node.health()))
                .filter(node -> agentId == null || agentId.isBlank() || agentId.equals(node.agentId()))
                .toList();
        Map<String, Boolean> present = new LinkedHashMap<>();
        for (TopologyGraph.TopologyNode node : nodes) {
            present.put(node.agentId(), true);
        }
        List<TopologyGraph.TopologyEdge> edges = graph.edges().stream()
                .filter(edge -> present.containsKey(edge.fromAgentId()) && present.containsKey(edge.toAgentId()))
                .toList();
        return new TopologyGraph(graph.generatedAt(), nodes, edges);
    }

    private static RelationType parseRelationType(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return RelationType.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException exception) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "unsupported relationType");
        }
    }
}
