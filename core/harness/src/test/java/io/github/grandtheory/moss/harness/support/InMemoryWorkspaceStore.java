package io.github.grandtheory.moss.harness.support;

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

    /** 一个 Principal 只有一个 Workspace：冲突时保留先写入的行。 */
    @Override
    public void save(Workspace workspace) {
        Optional<Workspace> byPrincipal =
                findByPrincipal(workspace.tenantId(), workspace.principalId());
        if (byPrincipal.isPresent()
                && !byPrincipal.get().workspaceId().equals(workspace.workspaceId())) {
            return;
        }
        workspaces.put(workspace.workspaceId(), workspace);
    }
}
