package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;

/** Principal → Workspace 策略：一个 Principal 只有一个 Workspace。 */
public final class WorkspaceService {

    private final WorkspaceStore workspaces;

    public WorkspaceService(WorkspaceStore workspaces) {
        this.workspaces = workspaces;
    }

    /**
     * 找到或创建 Principal 的 Workspace。
     *
     * <p>id 由 Principal 确定性推导：并发首次进入时两个线程写同一个 id，
     * 存储层按主键收敛，不会留下孤儿 Workspace。
     */
    public Workspace ensureFor(Principal principal) {
        return workspaces.findByPrincipal(principal.tenantId(), principal.principalId())
                .orElseGet(() -> {
                    Workspace created = new Workspace(
                            "ws_" + principal.principalId(),
                            principal.tenantId(),
                            principal.principalId(),
                            Workspace.relativePathFor(
                                    principal.tenantId(), principal.principalId()),
                            WorkspaceStatus.ACTIVE);
                    workspaces.save(created);
                    return workspaces.findByPrincipal(
                                    principal.tenantId(), principal.principalId())
                            .orElseThrow(() -> new IllegalStateException(
                                    "保存后未能读回 Workspace: " + created.workspaceId()));
                });
    }

    /** 读取可用 Workspace；不存在或已停用都按越权处理。 */
    public Workspace requireActive(String tenantId, String workspaceId) {
        return workspaces.findById(workspaceId)
                .filter(workspace -> workspace.tenantId().equals(tenantId))
                .filter(Workspace::active)
                .orElseThrow(() -> new TenancyAccessException(
                        "Workspace 不存在或已停用: " + workspaceId));
    }

}
