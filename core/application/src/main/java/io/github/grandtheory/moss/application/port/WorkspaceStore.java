package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.Workspace;

/** Workspace 持久化。 */
public interface WorkspaceStore {

    Optional<Workspace> findById(String workspaceId);

    Optional<Workspace> findByPrincipal(String tenantId, String principalId);

    /** 新增或整行更新；实现保证一个 Principal 只有一个 Workspace。 */
    void save(Workspace workspace);
}
