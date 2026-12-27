package io.github.grandtheory.moss.network.application;

import io.github.grandtheory.moss.network.application.port.AgentAuditStore;
import io.github.grandtheory.moss.network.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.application.port.AgentEndpointControl;
import io.github.grandtheory.moss.network.application.port.AgentGrantStore;
import io.github.grandtheory.moss.network.application.port.AgentTransport;
import io.github.grandtheory.moss.network.application.port.CapabilityAuthorizer;
import io.github.grandtheory.moss.network.application.port.DelegationTokenPort;
import io.github.grandtheory.moss.network.domain.AgentActions;
import io.github.grandtheory.moss.network.domain.AgentAuditRecord;
import io.github.grandtheory.moss.network.domain.AgentDescriptor;
import io.github.grandtheory.moss.network.domain.AgentErrorCode;
import io.github.grandtheory.moss.network.domain.AgentEvent;
import io.github.grandtheory.moss.network.domain.AgentEventSnapshot;
import io.github.grandtheory.moss.network.domain.AgentGrant;
import io.github.grandtheory.moss.network.domain.AgentInstance;
import io.github.grandtheory.moss.network.domain.AgentNetworkException;
import io.github.grandtheory.moss.network.domain.AgentPage;
import io.github.grandtheory.moss.network.domain.AgentQuery;
import io.github.grandtheory.moss.network.domain.AuditDecision;
import io.github.grandtheory.moss.network.domain.CommandEnvelope;
import io.github.grandtheory.moss.network.domain.CommandOutcome;
import io.github.grandtheory.moss.network.domain.DelegationToken;
import io.github.grandtheory.moss.network.domain.OperationDescriptor;
import io.github.grandtheory.moss.network.domain.ResourceScope;
import io.github.grandtheory.moss.network.domain.SubjectContext;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/** v41 进程内参考编排：目录/授权/委托/路由/Fake transport；不接 HTTP/WSS/DSH。 */
public final class AgentNetworkService {

    private final AgentDirectory directory;
    private final AgentGrantStore grants;
    private final DelegationTokenPort tokens;
    private final CapabilityAuthorizer authorizer;
    private final AgentTransport transport;
    private final AgentAuditStore auditStore;
    private final Map<String, AgentEndpointControl> endpoints;
    private final Clock clock;

    public AgentNetworkService(
            AgentDirectory directory,
            AgentGrantStore grants,
            DelegationTokenPort tokens,
            CapabilityAuthorizer authorizer,
            AgentTransport transport,
            AgentAuditStore auditStore,
            Map<String, AgentEndpointControl> endpoints,
            Clock clock) {
        this.directory = directory;
        this.grants = grants;
        this.tokens = tokens;
        this.authorizer = authorizer;
        this.transport = transport;
        this.auditStore = auditStore;
        this.endpoints = Map.copyOf(endpoints);
        this.clock = clock;
    }

    public void register(AgentInstance instance) {
        directory.register(instance);
    }

    public void saveGrant(AgentGrant grant) {
        grants.save(grant);
    }

    public AgentInstance instance(SubjectContext caller, String agentId) {
        return requireVisible(caller, agentId);
    }

    public List<AgentInstance> discover(SubjectContext caller) {
        return discover(caller, AgentQuery.all()).items();
    }

    public AgentPage discover(SubjectContext caller, AgentQuery query) {
        AgentQuery effective = query == null ? AgentQuery.all() : query;
        List<AgentInstance> matched = directory.list().stream()
                .filter(instance -> isVisible(caller, instance))
                .filter(instance -> matches(instance, effective))
                .sorted(Comparator.comparing(AgentInstance::agentId))
                .toList();
        int offset = parseCursor(effective.cursor());
        if (offset > matched.size()) {
            offset = matched.size();
        }
        int end = Math.min(matched.size(), offset + effective.limit());
        String next = end < matched.size() ? String.valueOf(end) : null;
        return new AgentPage(matched.subList(offset, end), next);
    }

    public AgentEventSnapshot snapshot(SubjectContext caller, String agentId, String streamId, long sinceSeq) {
        requireAction(caller, agentId, AgentActions.OBSERVE);
        return transport.snapshot(agentId, streamId, sinceSeq);
    }

    public AgentDescriptor describe(SubjectContext caller, String agentId) {
        requireAction(caller, agentId, AgentActions.INSPECT);
        return endpoint(agentId).describe();
    }

    public List<OperationDescriptor> help(SubjectContext caller, String agentId) {
        requireAction(caller, agentId, AgentActions.INSPECT);
        Set<String> effective = authorizer.effectiveActions(caller, agentId, clock.instant());
        return endpoint(agentId).help(effective);
    }

    public OperationDescriptor help(SubjectContext caller, String agentId, String operation) {
        return help(caller, agentId).stream()
                .filter(op -> op.name().equals(operation))
                .findFirst()
                .orElseThrow(this::notFound);
    }

    public CommandOutcome invoke(
            SubjectContext caller,
            List<String> actors,
            String agentId,
            String operation,
            Map<String, Object> args,
            ResourceScope resourceScope,
            String idempotencyKey,
            String correlationId) {
        AgentInstance instance = requireVisible(caller, agentId);
        Instant now = clock.instant();
        Set<String> effective = authorizer.effectiveActions(caller, agentId, now);
        AgentEndpointControl endpoint = endpoint(agentId);
        OperationDescriptor descriptor = endpoint.help(effective).stream()
                .filter(op -> op.name().equals(operation))
                .findFirst()
                .orElse(null);
        if (descriptor == null) {
            boolean declared = endpoint.operations().stream().anyMatch(op -> op.name().equals(operation));
            audit(caller, agentId, AgentActions.MESSAGE, operation, AuditDecision.DENY,
                    declared ? "not allowed" : "unsupported operation", correlationId);
            throw declared ? notFound() : unsupported();
        }

        ResourceScope scope = resourceScope == null ? ResourceScope.empty() : resourceScope;
        if (!resourceAllows(caller, instance, descriptor, scope, now)) {
            audit(caller, agentId, AgentActions.MESSAGE, operation, AuditDecision.DENY, "resource scope denied", correlationId);
            throw notFound();
        }

        DelegationToken token = tokens.issue(caller, actors, agentId, effective, scope,
                now.plus(Duration.ofSeconds(60)), 2, now);
        String commandId = "cmd-" + UUID.randomUUID();
        String effectiveCorrelationId = correlationId == null ? commandId : correlationId;
        CommandEnvelope command = new CommandEnvelope(
                commandId,
                effectiveCorrelationId,
                idempotencyKey == null ? commandId : idempotencyKey,
                agentId,
                operation,
                args,
                scope,
                token.toAuthContext(),
                now,
                now.plusMillis(descriptor.timeoutMs()));
        audit(caller, agentId, AgentActions.MESSAGE, operation, AuditDecision.ALLOW, "authorized", effectiveCorrelationId);
        return transport.send(command);
    }

    public List<AgentEvent> events(SubjectContext caller, String agentId, String streamId, long sinceSeq) {
        requireAction(caller, agentId, AgentActions.OBSERVE);
        return transport.events(agentId, streamId, sinceSeq);
    }

    private AgentInstance requireVisible(SubjectContext caller, String agentId) {
        AgentInstance instance = directory.find(agentId).orElse(null);
        if (instance == null || !isVisible(caller, instance)) {
            audit(caller, agentId, AgentActions.DISCOVER, null, AuditDecision.DENY, "not visible", null);
            throw notFound();
        }
        return instance;
    }

    private boolean isVisible(SubjectContext caller, AgentInstance instance) {
        if (!instance.tenantId().equals(caller.tenantId()) || !instance.active()) {
            return false;
        }
        if (instance.ownerPrincipalId().equals(caller.subjectId())) {
            return true;
        }
        if (instance.visibility() != io.github.grandtheory.moss.network.domain.Visibility.SHARED) {
            return false;
        }
        Set<String> effective = authorizer.effectiveActions(caller, instance.agentId(), clock.instant());
        return AgentActions.allows(effective, List.of(AgentActions.DISCOVER));
    }

    private void requireAction(SubjectContext caller, String agentId, String action) {
        requireVisible(caller, agentId);
        Set<String> effective = authorizer.effectiveActions(caller, agentId, clock.instant());
        if (!AgentActions.allows(effective, List.of(action))) {
            audit(caller, agentId, action, null, AuditDecision.DENY, "action denied", null);
            throw notFound();
        }
    }

    private static boolean matches(AgentInstance instance, AgentQuery query) {
        if (query.agentType() != null && !query.agentType().equals(instance.agentType())) {
            return false;
        }
        if (query.health() != null && query.health() != instance.health()) {
            return false;
        }
        if (query.capability() != null && instance.capabilities().stream()
                .noneMatch(capability -> capability.id().equals(query.capability()))) {
            return false;
        }
        return true;
    }

    private static int parseCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return 0;
        }
        try {
            int parsed = Integer.parseInt(cursor);
            if (parsed < 0) {
                throw new NumberFormatException("negative");
            }
            return parsed;
        } catch (NumberFormatException exception) {
            throw new AgentNetworkException(AgentErrorCode.VALIDATION, "invalid cursor");
        }
    }

    private void audit(
            SubjectContext caller,
            String agentId,
            String action,
            String operation,
            AuditDecision decision,
            String reason,
            String correlationId) {
        if (auditStore == null) {
            return;
        }
        auditStore.append(new AgentAuditRecord(
                caller.tenantId(),
                caller.subjectId(),
                caller.contextId(),
                agentId,
                action,
                operation,
                decision,
                reason,
                correlationId,
                clock.instant()));
    }

    private boolean resourceAllows(
            SubjectContext caller,
            AgentInstance instance,
            OperationDescriptor descriptor,
            ResourceScope scope,
            Instant now) {
        if (instance.ownerPrincipalId().equals(caller.subjectId())) {
            return true;
        }
        for (AgentGrant grant : grants.listAll()) {
            if (grant.activeAt(now)
                    && grant.agentId().equals(instance.agentId())
                    && grant.matches(caller.tenantId(), caller.subjectId(), caller.contextId())
                    && grant.resourceScope().allows(scope)
                    && AgentActions.allows(grant.actions(), descriptor.requiredActions())) {
                return true;
            }
        }
        return false;
    }

    private AgentEndpointControl endpoint(String agentId) {
        AgentEndpointControl endpoint = endpoints.get(agentId);
        if (endpoint == null) {
            throw new AgentNetworkException(AgentErrorCode.UNAVAILABLE, "agent endpoint unavailable");
        }
        return endpoint;
    }

    private AgentNetworkException notFound() {
        return new AgentNetworkException(AgentErrorCode.NOT_FOUND, "resource not available");
    }

    private AgentNetworkException unsupported() {
        return new AgentNetworkException(AgentErrorCode.UNSUPPORTED, "operation not supported");
    }
}
