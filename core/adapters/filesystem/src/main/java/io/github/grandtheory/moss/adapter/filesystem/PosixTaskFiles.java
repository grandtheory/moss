package io.github.grandtheory.moss.adapter.filesystem;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;

import io.github.grandtheory.moss.application.port.TaskFiles;
import io.github.grandtheory.moss.domain.Workspace;

/**
 * Task 目录的 POSIX 边界：创建 {@code workspace/tasks/<id>/files} 与
 * {@code workspace/tasks/<id>/sessions}，权限 700，可选 chown 到 Principal UID。
 *
 * <p>Principal 根由 {@link PosixWorkspaceFiles} 建立；Task 目录必须落在 DSH
 * Runtime 的 workspace 根下，才能与 Worker cwd、ResultPack 扫描同根
 * （{@code SessionRuntimeLocator}、技术设计 §12）。这里不接受绝对路径或
 * {@code ..}。
 */
public final class PosixTaskFiles implements TaskFiles {

    private static final Set<PosixFilePermission> DIR_700 =
            PosixFilePermissions.fromString("rwx------");

    private final Path storageRoot;
    private final boolean enforceOwnership;

    public PosixTaskFiles(Path storageRoot, boolean enforceOwnership) {
        if (storageRoot == null || !storageRoot.isAbsolute()) {
            throw new IllegalArgumentException("storageRoot 必须是绝对路径");
        }
        this.storageRoot = storageRoot.normalize();
        this.enforceOwnership = enforceOwnership;
    }

    @Override
    public void createTaskDirectories(TaskLocation location) {
        Path principal = relative(location.principalRelativePath(), "principalRelativePath");
        String expected = Workspace.relativePathFor(location.tenantId(), location.principalId());
        if (!principal.toString().equals(expected)) {
            throw new IllegalArgumentException(
                    "principalRelativePath 与归属不一致: " + location.principalRelativePath());
        }
        Path task = relative(location.taskRelativePath(), "taskRelativePath");
        if (task.getNameCount() != 2 || !"tasks".equals(task.getName(0).toString())) {
            throw new IllegalArgumentException(
                    "taskRelativePath 必须是 tasks/<id>: " + location.taskRelativePath());
        }

        Path principalRoot = storageRoot.resolve(principal).normalize();
        Path workspaceRoot = principalRoot.resolve(Workspace.RUNTIME_DIR).normalize();
        Path tasksRoot = workspaceRoot.resolve(task.getName(0)).normalize();
        Path taskRoot = workspaceRoot.resolve(task).normalize();
        if (!principalRoot.startsWith(storageRoot) || principalRoot.equals(storageRoot)) {
            throw new IllegalStateException("Principal 根越界: " + principalRoot);
        }
        // workspace 由 provision 建立；这里不静默重建一条未加固的目录链。
        if (!Files.isDirectory(workspaceRoot, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("Principal workspace 未 provision: " + workspaceRoot);
        }
        if (!tasksRoot.startsWith(workspaceRoot) || tasksRoot.equals(workspaceRoot)) {
            throw new IllegalStateException("Task 根越界: " + tasksRoot);
        }
        if (!taskRoot.startsWith(tasksRoot) || taskRoot.equals(tasksRoot)) {
            throw new IllegalStateException("Task 根越界: " + taskRoot);
        }

        requireNoSymlinkComponents(taskRoot);
        // tasks 是 Worker 进入 cwd 的必经父目录：显式 700，隔离模式下交给 Principal。
        ensureDirectory(tasksRoot);
        ensureDirectory(taskRoot);
        ensureDirectory(taskRoot.resolve("files"));
        ensureDirectory(taskRoot.resolve("sessions"));
        requireNoSymlinkComponents(taskRoot);
        if (enforceOwnership) {
            chown(tasksRoot, location.osUid());
            chownRecursively(taskRoot, location.osUid());
        }
    }

    private static Path relative(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
        Path path = Path.of(value);
        if (path.isAbsolute()) {
            throw new IllegalArgumentException(field + " 不能是绝对路径: " + value);
        }
        for (Path segment : path) {
            if ("..".equals(segment.toString())) {
                throw new IllegalArgumentException(field + " 不能包含 ..: " + value);
            }
        }
        return path.normalize();
    }

    private static void ensureDirectory(Path path) {
        try {
            Files.createDirectories(path);
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("不是目录: " + path);
            }
            Files.setPosixFilePermissions(path, DIR_700);
        } catch (IOException failure) {
            throw new IllegalStateException("无法建立 Task 目录: " + path, failure);
        }
    }

    private void requireNoSymlinkComponents(Path taskRoot) {
        Path current = storageRoot;
        for (Path segment : storageRoot.relativize(taskRoot)) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalStateException("Task 路径包含符号链接: " + current);
            }
        }
        for (String child : List.of("files", "sessions")) {
            Path path = taskRoot.resolve(child);
            if (Files.isSymbolicLink(path)) {
                throw new IllegalStateException("Task 子目录是符号链接: " + path);
            }
        }
    }

    private static void chown(Path path, int osUid) {
        chown(path, false, osUid);
    }

    private static void chownRecursively(Path root, int osUid) {
        chown(root, true, osUid);
    }

    private static void chown(Path path, boolean recursive, int osUid) {
        List<String> command = recursive
                ? List.of("chown", "-R", "-h", osUid + ":" + osUid, path.toString())
                : List.of("chown", "-h", osUid + ":" + osUid, path.toString());
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = process.waitFor();
            if (code != 0) {
                throw new IllegalStateException(
                        "无法建立 Task 文件隔离：chown 失败（exit=" + code + "）: " + output.strip());
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法建立 Task 文件隔离：chown 不可用", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("无法建立 Task 文件隔离：chown 被中断", interrupted);
        }
    }
}
