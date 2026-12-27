package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public final class DirectoryService {
    public static final int MAX_DESCRIPTION_CHARS = 1024;
    public static final int MAX_INSTRUCTIONS_BYTES = 32 * 1024;

    private final AgentDirectory directory;
    private final AuditService audit;
    private final Clock clock;

    public DirectoryService(AgentDirectory directory, AuditService audit, Clock clock) {
        this.directory = directory;
        this.audit = audit;
        this.clock = clock;
    }

    public static void validateProfileFields(String description, String instructions) {
        if (description != null
                && description.codePointCount(0, description.length()) > MAX_DESCRIPTION_CHARS) {
            throw new NetworkException(NetworkErrorCode.VALIDATION,
                    "description must be at most 1024 characters");
        }
        if (instructions != null
                && instructions.getBytes(StandardCharsets.UTF_8).length > MAX_INSTRUCTIONS_BYTES) {
            throw new NetworkException(NetworkErrorCode.VALIDATION,
                    "instructions must be at most 32 KiB");
        }
    }

    private static String normalizeProfile(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    public AgentInstance register(String agentId, String agentType, String runtimeRef, String displayName,
                                  String protocolVersion, String catalogVersion,
                                  Map<String, Object> capabilitySummary, boolean listed,
                                  Map<String, Object> metadata) {
        return register(agentId, agentType, runtimeRef, displayName, null, null,
                protocolVersion, catalogVersion, capabilitySummary, listed, metadata);
    }

    public AgentInstance register(String agentId, String agentType, String runtimeRef, String displayName,
                                  String description, String instructions,
                                  String protocolVersion, String catalogVersion,
                                  Map<String, Object> capabilitySummary, boolean listed,
                                  Map<String, Object> metadata) {
        description = normalizeProfile(description);
        instructions = normalizeProfile(instructions);
        validateProfileFields(description, instructions);
        if (directory.find(agentId).isPresent()) {
            throw new NetworkException(NetworkErrorCode.CONFLICT, "agent already registered");
        }
        Instant now = clock.instant();
        AgentInstance instance = new AgentInstance(agentId, agentType, runtimeRef, displayName,
                description, instructions, protocolVersion, catalogVersion, capabilitySummary,
                listed, now, now, null, metadata);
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
                        || capabilityMatches(instance.capabilitySummary(), capability))
                .toList();
    }

    private static boolean capabilityMatches(Map<String, Object> capabilitySummary, String capability) {
        if (capabilitySummary.containsKey(capability)) {
            return true;
        }
        for (Object value : capabilitySummary.values()) {
            if ((value instanceof String || value instanceof Number || value instanceof Boolean)
                    && String.valueOf(value).equals(capability)) {
                return true;
            }
        }
        return false;
    }

    public AgentInstance updateHello(String agentId, String agentType, String runtimeRef, String displayName,
                                     String protocolVersion, String catalogVersion,
                                     Map<String, Object> capabilities, Map<String, Object> metadata) {
        return updateHello(agentId, agentType, runtimeRef, displayName, null, null,
                protocolVersion, catalogVersion, capabilities, metadata);
    }

    public AgentInstance updateHello(String agentId, String agentType, String runtimeRef, String displayName,
                                     String description, String instructions,
                                     String protocolVersion, String catalogVersion,
                                     Map<String, Object> capabilities, Map<String, Object> metadata) {
        description = normalizeProfile(description);
        instructions = normalizeProfile(instructions);
        validateProfileFields(description, instructions);
        getActive(agentId);
        Instant now = clock.instant();
        directory.updateHello(agentId, agentType, runtimeRef, displayName, description, instructions,
                protocolVersion, catalogVersion, capabilities, metadata, now);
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
