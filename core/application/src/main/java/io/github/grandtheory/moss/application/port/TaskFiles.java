package io.github.grandtheory.moss.application.port;

/**
 * 建立 Task 的存储目录；Principal 根仍由 {@link WorkspaceFiles} 负责。
 */
@FunctionalInterface
public interface TaskFiles {

    void createTaskDirectories(TaskLocation location);

    /**
     * @param principalRelativePath Principal 目录的相对路径
     *                              （{@code Workspace.relativePath()}）
     * @param taskRelativePath      相对 DSH Runtime workspace 根，例如 {@code tasks/t_123}
     */
    record TaskLocation(
            String tenantId,
            String principalId,
            String principalRelativePath,
            String taskRelativePath,
            int osUid) {
    }
}
