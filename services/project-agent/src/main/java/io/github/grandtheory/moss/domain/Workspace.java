package io.github.grandtheory.moss.domain;

import java.nio.file.Path;
import java.util.Objects;

/**
 * 一个 Principal 的持久工作区，与 Principal 是 1:1。
 *
 * <p>{@code relativePath} 相对存储根（NAS 挂载点），且必须等于
 * {@link #relativePathFor(String, String)} 的结果：路径是归属的一部分，
 * 不能由存储里的一行单独决定。绝对位置由文件系统适配器结合存储根解析。
 */
public record Workspace(
        String workspaceId,
        String tenantId,
        String principalId,
        String relativePath,
        WorkspaceStatus status) {

    /** Principal 目录下 DSH Runtime 的工作目录；Task 目录、Worker cwd 与产物扫描同根。 */
    public static final String RUNTIME_DIR = "workspace";

    public Workspace {
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireText(relativePath, "relativePath");
        DomainChecks.requirePresent(status, "status");
        Path path = Path.of(relativePath);
        if (path.isAbsolute()) {
            throw new IllegalArgumentException("workspace relativePath 不能是绝对路径: " + relativePath);
        }
        for (Path segment : path) {
            if (Objects.equals(segment.toString(), "..")) {
                throw new IllegalArgumentException("workspace relativePath 不能包含 ..: " + relativePath);
            }
        }
        String expected = relativePathFor(tenantId, principalId);
        if (!relativePath.equals(expected)) {
            throw new IllegalArgumentException(
                    "workspace relativePath 必须为 " + expected + "，实际: " + relativePath);
        }
    }

    /** Principal 目录的规范相对路径；Workspace 归属与文件边界都以它为准。 */
    public static String relativePathFor(String tenantId, String principalId) {
        return "tenants/" + tenantId + "/principals/" + principalId;
    }

    public boolean active() {
        return status == WorkspaceStatus.ACTIVE;
    }
}
