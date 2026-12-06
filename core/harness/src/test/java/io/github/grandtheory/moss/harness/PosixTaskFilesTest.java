package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.filesystem.PosixTaskFiles;
import io.github.grandtheory.moss.application.port.TaskFiles;

class PosixTaskFilesTest {

    @TempDir
    Path storageRoot;

    @Test
    void createsTaskDirectoriesUnderPrincipalWorkspace() {
        var files = new PosixTaskFiles(storageRoot, false);
        files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "tasks/t_1", 31003));

        Path taskRoot = storageRoot.resolve("tenants/t_1/principals/p_1/tasks/t_1");
        assertThat(Files.isDirectory(taskRoot)).isTrue();
        assertThat(Files.isDirectory(taskRoot.resolve("files"))).isTrue();
        assertThat(Files.isDirectory(taskRoot.resolve("sessions"))).isTrue();
    }

    @Test
    void rejectsPathTraversalAndMismatchedWorkspace() {
        var files = new PosixTaskFiles(storageRoot, false);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_1", "../escape", 31003)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> files.createTaskDirectories(new TaskFiles.TaskLocation(
                "t_1", "p_1", "tenants/t_1/principals/p_2", "tasks/t_1", 31003)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
