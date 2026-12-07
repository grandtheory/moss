package io.github.grandtheory.moss.application;

import java.nio.file.Path;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/**
 * 按归属链解析 Runtime 路径；只算路径，不做 IO。
 *
 * <p>任何一环不存在或已停用都返回空，调用方按「会话不可启动 Runtime」处理。
 */
public final class SessionRuntimeLocator implements RuntimeLocationLookup {

    private final SessionStore sessions;
    private final TenantStore tenants;
    private final PrincipalStore principals;
    private final WorkspaceStore workspaces;
    private final AgentCatalog agents;
    private final Path storageRoot;

    public SessionRuntimeLocator(SessionStore sessions, TenantStore tenants,
                                 PrincipalStore principals, WorkspaceStore workspaces,
                                 AgentCatalog agents, Path storageRoot) {
        if (storageRoot == null || !storageRoot.isAbsolute()) {
            throw new IllegalArgumentException("storageRoot 必须是绝对路径");
        }
        this.sessions = sessions;
        this.tenants = tenants;
        this.principals = principals;
        this.workspaces = workspaces;
        this.agents = agents;
        this.storageRoot = storageRoot.normalize();
    }

    @Override
    public Optional<RuntimeLocation> locate(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return Optional.empty();
        }
        return sessions.find(sessionId).filter(Session::resumable).flatMap(this::locate);
    }

    private Optional<RuntimeLocation> locate(Session session) {
        SessionScope scope = session.scope();
        return tenants.find(scope.tenantId())
                .filter(Tenant::active)
                .flatMap(tenant -> principals.find(scope.tenantId(), scope.principalId())
                        .filter(Principal::active)
                        .flatMap(principal -> workspaces.findById(scope.workspaceId())
                                .filter(Workspace::active)
                                .filter(workspace -> workspace.tenantId().equals(scope.tenantId()))
                                .filter(workspace -> workspace.principalId().equals(scope.principalId()))
                                .flatMap(workspace -> agents.find(scope.tenantId(), scope.agentId())
                                        .filter(Agent::active)
                                        .filter(agent -> agent.principalId().equals(scope.principalId()))
                                        .map(agent -> location(scope, workspace, principal)))));
    }

    private RuntimeLocation location(SessionScope scope, Workspace workspace, Principal principal) {
        Path root = storageRoot.resolve(workspace.relativePath()).normalize();
        if (!root.startsWith(storageRoot)) {
            throw new IllegalStateException("Workspace 路径越界: " + workspace.relativePath());
        }
        return new RuntimeLocation(
                scope.tenantId(),
                scope.principalId(),
                scope.workspaceId(),
                principal.osUid(),
                root,
                root.resolve(Workspace.RUNTIME_DIR),
                root.resolve("sessions"),
                root.resolve("tmp"),
                root.resolve("home"),
                root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }
}
