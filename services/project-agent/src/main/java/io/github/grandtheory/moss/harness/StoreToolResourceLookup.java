package io.github.grandtheory.moss.harness;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.application.toolguard.ResourceRef;
import io.github.grandtheory.moss.application.toolguard.ToolResourceLookup;

/** 用现有 stores 校验跨 Principal 资源确实存在且 owner 匹配。 */
final class StoreToolResourceLookup implements ToolResourceLookup {

    private final SessionStore sessions;
    private final WorkspaceStore workspaces;
    private final AgentCatalog agents;

    StoreToolResourceLookup(SessionStore sessions, WorkspaceStore workspaces,
                            AgentCatalog agents) {
        this.sessions = sessions;
        this.workspaces = workspaces;
        this.agents = agents;
    }

    @Override
    public boolean existsOwnedBy(ResourceRef resource, String tenantId) {
        return switch (resource.kind()) {
            case SESSION -> sessions.find(resource.resourceId())
                    .filter(session -> session.scope().tenantId().equals(tenantId)
                            && session.scope().principalId().equals(resource.ownerPrincipalId()))
                    .isPresent();
            case WORKSPACE -> workspaces.findById(resource.resourceId())
                    .filter(workspace -> workspace.tenantId().equals(tenantId)
                            && workspace.principalId().equals(resource.ownerPrincipalId()))
                    .isPresent();
            case AGENT -> agents.find(tenantId, resource.resourceId())
                    .filter(agent -> agent.principalId().equals(resource.ownerPrincipalId()))
                    .isPresent();
            case TENANT -> false;
        };
    }
}
