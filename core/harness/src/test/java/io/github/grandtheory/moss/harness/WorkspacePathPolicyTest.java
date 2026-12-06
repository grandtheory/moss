package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.toolguard.WorkspacePathPolicy;

/** T2：相对路径只能落在 workspace 内，符号链接不能逃逸。 */
class WorkspacePathPolicyTest {

    @TempDir
    Path tempDir;

    private Path workspace;

    @BeforeEach
    void setUp() throws Exception {
        workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("a.txt"), "hello");
        Path outside = tempDir.resolve("outside");
        Files.createDirectories(outside);
        Files.writeString(outside.resolve("secret.txt"), "secret");
        Files.createSymbolicLink(workspace.resolve("file-link"), outside.resolve("secret.txt"));
        Files.createSymbolicLink(workspace.resolve("dir-link"), outside);
    }

    @Test
    void resolvesExistingAndFuturePathsInsideWorkspace() {
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "a.txt")).isPresent();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "sub/new.txt")).isPresent();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "sub/../a.txt")).isPresent();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "./sub/../a.txt")).isPresent();
    }

    @Test
    void rejectsBlankAbsoluteAndRootItself() {
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, null)).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "  ")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "/etc/passwd")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, ".")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "sub/..")).isEmpty();
    }

    @Test
    void rejectsTraversalOutsideWorkspace() {
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "../outside/secret.txt")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "sub/../../outside"))
                .isEmpty();
    }

    @Test
    void rejectsSymbolicLinkEscapes() {
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "file-link")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "dir-link/secret.txt"))
                .isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(workspace, "dir-link/new.txt"))
                .isEmpty();
    }

    @Test
    void resolvesDotDotPhysicallyAfterSymlinks() {
        // 字面 normalize 会得到 workspace/outside/secret.txt（在 workspace 内），
        // 但内核先解 dir-link 再应用 `..`，实际落在 workspace 外。
        assertThat(WorkspacePathPolicy.resolveWithin(
                workspace, "dir-link/../outside/secret.txt")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(
                workspace, "dir-link/../outside/new.txt")).isEmpty();
        assertThat(WorkspacePathPolicy.resolveWithin(
                workspace, "file-link/../secret.txt")).isEmpty();
    }
}
