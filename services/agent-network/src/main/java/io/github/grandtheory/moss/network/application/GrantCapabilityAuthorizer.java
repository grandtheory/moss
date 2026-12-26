package io.github.grandtheory.moss.network.application;

import io.github.grandtheory.moss.network.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.application.port.AgentGrantStore;
import io.github.grandtheory.moss.network.application.port.CapabilityAuthorizer;
import io.github.grandtheory.moss.network.domain.AgentActions;
import io.github.grandtheory.moss.network.domain.AgentGrant;
import io.github.grandtheory.moss.network.domain.AgentInstance;
import io.github.grandtheory.moss.network.domain.SubjectContext;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Optional;
import java.util.Set;

/** 参考授权器：owner 对自有实例拥有全部动作；其他调用方只拿有效 Grant 的并集。 */
public final class GrantCapabilityAuthorizer implements CapabilityAuthorizer {

    private final AgentDirectory directory;
    private final AgentGrantStore grants;

    public GrantCapabilityAuthorizer(AgentDirectory directory, AgentGrantStore grants) {
        this.directory = directory;
        this.grants = grants;
    }

    @Override
    public Set<String> effectiveActions(SubjectContext caller, String agentId, Instant now) {
        Optional<AgentInstance> found = directory.find(agentId);
        if (found.isEmpty()) {
            return Set.of();
        }
        AgentInstance instance = found.get();
        if (!instance.tenantId().equals(caller.tenantId()) || !instance.active()) {
            return Set.of();
        }
        if (instance.ownerPrincipalId().equals(caller.subjectId())) {
            return Set.of(AgentActions.WILDCARD);
        }
        Set<String> actions = new LinkedHashSet<>();
        for (AgentGrant grant : grants.listAll()) {
            if (grant.activeAt(now)
                    && grant.agentId().equals(agentId)
                    && grant.matches(caller.tenantId(), caller.subjectId(), caller.contextId())) {
                actions.addAll(grant.actions());
            }
        }
        return Set.copyOf(actions);
    }
}
