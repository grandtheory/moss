package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.filesystem.PosixTaskFiles;
import io.github.grandtheory.moss.application.port.TaskFiles;

class PosixTaskFilesTest {

    @TempDir
    Path storageRoot;

    @Test
    void createsTaskDirectoriesUnderPrincipalWorkspace() throws IOException {
        provisionWorkspace();
        var files = new PosixTaskFiles(storageRoot, false);
        files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "tasks/t_1", 31003));

        Path taskRoot = storageRoot.resolve("tenants/t_1/principals/p_1/workspace/tasks/t_1");
        assertThat(Files.isDirectory(taskRoot)).isTrue();
        assertThat(Files.isDirectory(taskRoot.resolve("files"))).isTrue();
        assertThat(Files.isDirectory(taskRoot.resolve("sessions"))).isTrue();
        // tasks 是 Worker 进入 cwd 的必经父目录，必须 700。
        assertThat(Files.getPosixFilePermissions(taskRoot.getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        // Task 目录不能落在 Principal 根，那里不是 Worker cwd / ResultPack 的扫描根。
        assertThat(Files.exists(storageRoot.resolve("tenants/t_1/principals/p_1/tasks")))
                .isFalse();
    }

    @Test
    void rejectsPathTraversalAndMismatchedWorkspace() {
        var files = new PosixTaskFiles(storageRoot, false);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "../escape", 31003)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "tasks/a/b", 31003)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_2", "tasks/t_1", 31003)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requiresProvisionedWorkspaceAndRejectsSymlinkTasksRoot() throws IOException {
        var files = new PosixTaskFiles(storageRoot, false);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "tasks/t_1", 31003)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未 provision");

        provisionWorkspace();
        Path target = Files.createDirectories(storageRoot.resolve("elsewhere"));
        Files.createSymbolicLink(
                storageRoot.resolve("tenants/t_1/principals/p_1/workspace/tasks"), target);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "tasks/t_1", 31003)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("符号链接");
    }

    private void provisionWorkspace() throws IOException {
        Files.createDirectories(storageRoot.resolve("tenants/t_1/principals/p_1/workspace"));
    }
}
