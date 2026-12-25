package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class DirectoryService {
    private final AgentDirectory directory;
    private final AuditService audit;
    private final Clock clock;

    public DirectoryService(AgentDirectory directory, AuditService audit, Clock clock) {
        this.directory = directory;
        this.audit = audit;
        this.clock = clock;
    }

    public AgentInstance register(String agentId, String agentType, String runtimeRef, String displayName,
                                  String protocolVersion, String catalogVersion,
                                  Map<String, Object> capabilitySummary, boolean listed,
                                  Map<String, Object> metadata) {
        if (directory.find(agentId).isPresent()) {
            throw new NetworkException(NetworkErrorCode.CONFLICT, "agent already registered");
        }
        Instant now = clock.instant();
        AgentInstance instance = new AgentInstance(agentId, agentType, runtimeRef, displayName,
                protocolVersion, catalogVersion, capabilitySummary, listed, now, now, null, metadata);
        directory.register(instance);
        audit.safeAppend("INSTANCE_REGISTER", AuditDecision.ACCEPTED, null, null, agentId, null,
                null, null, "ADMIN", null, null, Map.of());
        return instance;
    }

    public AgentInstance get(String agentId) {
        return directory.find(agentId)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "agent not found"));
    }

    public AgentInstance getActive(String agentId) {
        AgentInstance instance = get(agentId);
        if (!instance.active()) {
            throw new NetworkException(NetworkErrorCode.NOT_FOUND, "agent not found");
        }
        return instance;
    }

    public List<AgentInstance> list() {
        return directory.list().stream()
                .filter(AgentInstance::active)
                .sorted(Comparator.comparing(AgentInstance::agentId))
                .toList();
    }

    public List<AgentInstance> listAll() {
        return directory.list().stream().sorted(Comparator.comparing(AgentInstance::agentId)).toList();
    }

    public List<AgentInstance> listListed(String agentType, String capability) {
        return list().stream()
                .filter(AgentInstance::listed)
                .filter(instance -> agentType == null || agentType.isBlank()
                        || agentType.equals(instance.agentType()))
                .filter(instance -> capability == null || capability.isBlank()
                        || instance.capabilitySummary().containsKey(capability)
                        || instance.capabilitySummary().values().stream()
                        .anyMatch(value -> value != null && String.valueOf(value).equals(capability)))
                .toList();
    }

    public AgentInstance updateHello(String agentId, String agentType, String runtimeRef, String displayName,
                                     String protocolVersion, String catalogVersion,
                                     Map<String, Object> capabilities, Map<String, Object> metadata) {
        getActive(agentId);
        Instant now = clock.instant();
        directory.updateHello(agentId, agentType, runtimeRef, displayName, protocolVersion,
                catalogVersion, capabilities, metadata, now);
        return getActive(agentId);
    }

    public AgentInstance setListed(String agentId, boolean listed) {
        getActive(agentId);
        Instant now = clock.instant();
        directory.setListed(agentId, listed, now);
        audit.safeAppend("INSTANCE_UPDATE", AuditDecision.ACCEPTED, null, null, agentId, null,
                null, null, "ADMIN", null, null, Map.of("listed", listed));
        return getActive(agentId);
    }

    public AgentInstance revoke(String agentId) {
        AgentInstance current = get(agentId);
        if (!current.active()) {
            return current;
        }
        Instant now = clock.instant();
        directory.revoke(agentId, now);
        audit.safeAppend("INSTANCE_REVOKE", AuditDecision.ACCEPTED, null, null, agentId, null,
                null, null, "ADMIN", null, null, Map.of());
        return get(agentId);
    }

    public Optional<AgentInstance> find(String agentId) {
        return directory.find(agentId);
    }
}
