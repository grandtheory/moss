package io.github.grandtheory.moss.network.service.adapter.http;

import io.github.grandtheory.moss.network.service.application.AuditService;
import io.github.grandtheory.moss.network.service.application.ConnectionService;
import io.github.grandtheory.moss.network.service.application.CredentialService;
import io.github.grandtheory.moss.network.service.application.DirectoryService;
import io.github.grandtheory.moss.network.service.application.GatewayService;
import io.github.grandtheory.moss.network.service.application.TopologyService;
import io.github.grandtheory.moss.network.service.domain.AgentCredential;
import io.github.grandtheory.moss.network.service.domain.AuditRecord;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AgentRelation;
import io.github.grandtheory.moss.network.service.domain.GatewayStatus;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.RelationType;
import jakarta.servlet.http.HttpServletResponse;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/admin")
public class AdminController {
    private final DirectoryService directory;
    private final CredentialService credentials;
    private final ConnectionService connections;
    private final GatewayService gateways;
    private final TopologyService topology;
    private final AuditService audit;

    public AdminController(DirectoryService directory, CredentialService credentials,
                           ConnectionService connections, GatewayService gateways, TopologyService topology,
                           AuditService audit) {
        this.directory = directory;
        this.credentials = credentials;
        this.connections = connections;
        this.gateways = gateways;
        this.topology = topology;
        this.audit = audit;
    }

    @GetMapping("/instances")
    public List<ApiModels.AgentDescriptor> instances() {
        return directory.listAll().stream()
                .map(instance -> ApiMapper.descriptor(instance, connections))
                .toList();
    }

    @PostMapping("/instances")
    public ApiModels.AgentDescriptor register(@RequestBody ApiModels.RegisterInstanceRequest request) {
        AgentInstance instance = directory.register(request.agentId(), request.agentType(),
                request.runtimeRef(), request.displayName(), request.description(), request.instructions(),
                request.protocolVersion() == null ? "v1" : request.protocolVersion(),
                request.catalogVersion() == null ? "v1" : request.catalogVersion(),
                request.capabilitySummary(), Boolean.TRUE.equals(request.listed()), request.metadata());
        return ApiMapper.descriptor(instance, connections);
    }

    @PostMapping("/instances/{agentId}/credentials")
    public ApiModels.IssuedCredential issueCredential(@PathVariable String agentId,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        CredentialService.Issued issued = credentials.issue(agentId, expiresAt(body));
        return issued(issued);
    }

    @PostMapping("/instances/{agentId}/credentials/rotate")
    public ApiModels.IssuedCredential rotateCredential(@PathVariable String agentId,
                                                       @RequestBody(required = false) Map<String, Object> body) {
        CredentialService.Issued issued = credentials.rotate(agentId, expiresAt(body));
        connections.closeForAgent(agentId, "REVOKED");
        return issued(issued);
    }

    @DeleteMapping("/instances/{agentId}/credentials/{credentialId}")
    public void revokeCredential(@PathVariable String agentId, @PathVariable String credentialId,
                                 HttpServletResponse response) {
        AgentCredential credential = credentials.listByAgent(agentId).stream()
                .filter(item -> item.credentialId().equals(credentialId))
                .findFirst()
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "credential not found"));
        if (credential.revokedAt() == null) {
            credentials.revoke(credentialId);
            connections.closeForCredential(agentId, credentialId, "REVOKED");
        }
        response.setStatus(HttpServletResponse.SC_NO_CONTENT);
    }

    @PostMapping("/instances/{agentId}/revoke")
    public ApiModels.AgentDescriptor revokeInstance(@PathVariable String agentId) {
        AgentInstance revoked = directory.revoke(agentId);
        connections.closeForAgent(agentId, "REVOKED");
        return ApiMapper.descriptor(revoked, connections);
    }

    @PostMapping("/instances/{agentId}/listed")
    public ApiModels.AgentDescriptor updateListed(@PathVariable String agentId,
                                                  @RequestBody Map<String, Object> body) {
        Object rawListed = body == null ? null : body.get("listed");
        if (!(rawListed instanceof Boolean listed)) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "listed must be a boolean");
        }
        return ApiMapper.descriptor(directory.setListed(agentId, listed), connections);
    }

    @GetMapping("/gateways")
    public List<ApiModels.GatewayView> gateways() {
        return gateways.list().stream().map(ApiMapper::gateway).toList();
    }

    @PostMapping("/gateways/{gatewayId}/status")
    public ApiModels.GatewayView updateGatewayStatus(@PathVariable String gatewayId,
                                                     @RequestBody Map<String, Object> body) {
        Object rawStatus = body == null ? null : body.get("status");
        if (rawStatus == null) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "status is required");
        }
        GatewayStatus status;
        try {
            status = GatewayStatus.valueOf(String.valueOf(rawStatus).trim().toUpperCase());
        } catch (IllegalArgumentException exception) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "unsupported gateway status");
        }
        return ApiMapper.gateway(gateways.updateStatus(gatewayId, status));
    }

    @GetMapping("/audit")
    public List<AuditRecord> audit() {
        return audit.list();
    }

    @PostMapping("/relations")
    public AgentRelation createRelation(@RequestBody ApiModels.CreateRelationRequest request) {
        RelationType type = parseRelationType(request.relationType());
        Map<String, Object> attributes = request.attributes() == null ? Map.of() : request.attributes();
        return topology.createRelation(type, request.fromAgentId(), request.toAgentId(), attributes);
    }

    @DeleteMapping("/relations/{relationId}")
    public AgentRelation revokeRelation(@PathVariable String relationId) {
        return topology.revokeRelation(relationId);
    }

    private static Instant expiresAt(Map<String, Object> body) {
        if (body == null || body.get("expiresAt") == null) {
            return null;
        }
        String raw = String.valueOf(body.get("expiresAt")).trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return Instant.parse(raw);
        } catch (DateTimeParseException exception) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "expiresAt must be ISO-8601 instant");
        }
    }

    private static ApiModels.IssuedCredential issued(CredentialService.Issued issued) {
        return new ApiModels.IssuedCredential(issued.credentialId(), issued.credential().agentId(),
                issued.rawToken(), issued.credential().issuedAt(), issued.credential().expiresAt());
    }

    private static RelationType parseRelationType(String value) {
        if (value == null || value.isBlank()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "relationType is required");
        }
        try {
            return RelationType.valueOf(value.trim().toUpperCase());
        } catch (IllegalArgumentException exception) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "unsupported relationType");
        }
    }
}
