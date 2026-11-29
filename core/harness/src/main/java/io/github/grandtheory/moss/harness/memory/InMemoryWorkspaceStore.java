package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.Workspace;

/** 契约测试用的内存 Workspace 表。 */
public final class InMemoryWorkspaceStore implements WorkspaceStore {

    private final Map<String, Workspace> workspaces = new ConcurrentHashMap<>();

    @Override
    public Optional<Workspace> findById(String workspaceId) {
        return Optional.ofNullable(workspaces.get(workspaceId));
    }

    @Override
    public Optional<Workspace> findByPrincipal(String tenantId, String principalId) {
        return workspaces.values().stream()
                .filter(workspace -> workspace.tenantId().equals(tenantId))
                .filter(workspace -> workspace.principalId().equals(principalId))
                .findFirst();
    }

    /** 一个 Principal 只有一个 Workspace：不同 id 的第二个 Workspace 直接拒绝。 */
    @Override
    public synchronized void save(Workspace workspace) {
        Workspace existing = workspaces.get(workspace.workspaceId());
        if (existing != null
                && (!existing.tenantId().equals(workspace.tenantId())
                || !existing.principalId().equals(workspace.principalId()))) {
            throw new IllegalStateException(
                    "workspace_id 已属于其他租户或 Principal: " + workspace.workspaceId());
        }
        Optional<Workspace> byPrincipal =
                findByPrincipal(workspace.tenantId(), workspace.principalId());
        if (byPrincipal.isPresent()
                && !byPrincipal.get().workspaceId().equals(workspace.workspaceId())) {
            throw new IllegalStateException(
                    "Principal 已有 Workspace: " + byPrincipal.get().workspaceId());
        }
        workspaces.put(workspace.workspaceId(), workspace);
    }
}
