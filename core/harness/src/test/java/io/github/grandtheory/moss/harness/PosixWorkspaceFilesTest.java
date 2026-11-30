package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** v4 目录布局与权限；chown/跨 UID 由 Linux 验收覆盖，这里验证本机可验部分。 */
class PosixWorkspaceFilesTest {

    @TempDir
    Path tempDir;

    @Test
    void createsPrivateTreeAndIsIdempotent() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Files.createDirectories(shared.resolve("profiles"));
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);

        files.provision(location);

        assertThat(perms(location.principalRoot().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwx--x--x"));
        for (Path path : new Path[]{
                location.principalRoot(), location.workspaceRoot(), location.sessionsRoot(),
                location.principalRoot().resolve("storages"),
                location.tmpRoot(), location.homeRoot(), location.dshHome(),
                location.dshHome().resolve("npm-cache")}) {
            assertThat(perms(path)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        }
        assertThat(Files.isSymbolicLink(location.dshHome().resolve("profiles"))).isTrue();
        assertThat(Files.readSymbolicLink(location.dshHome().resolve("profiles")))
                .isEqualTo(shared.resolve("profiles"));

        files.provision(location);
        assertThat(perms(location.principalRoot()))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
    }

    @Test
    void securesExistingUserEnv() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);
        files.provision(location);
        Path env = location.workspaceRoot().resolve(".env");
        Files.writeString(env, "MY_KEY=value\n");
        Files.setPosixFilePermissions(env, PosixFilePermissions.fromString("rw-r--r--"));

        files.provision(location);

        assertThat(perms(env)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
    }

    @Test
    void rejectsStorageRootSymlink() throws Exception {
        Path real = tempDir.resolve("real-storage").toAbsolutePath();
        Files.createDirectories(real);
        Path link = tempDir.resolve("storage-link").toAbsolutePath();
        Files.createSymbolicLink(link, real);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                link, tempDir.resolve("dsh-home").toAbsolutePath(), false);

        assertThatThrownBy(() -> files.provision(location(link)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("符号链接");
    }

    @Test
    void rejectsWritableStorageRoot() throws Exception {
        Path storage = tempDir.resolve("storage-writable").toAbsolutePath();
        Files.createDirectories(storage);
        Files.setPosixFilePermissions(storage, PosixFilePermissions.fromString("rwxrwxrwx"));
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                storage, tempDir.resolve("dsh-home").toAbsolutePath(), false);

        assertThatThrownBy(() -> files.provision(location(storage)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("group/other");
    }

    @Test
    void rejectsSymlinkComponent() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path outside = tempDir.resolve("outside").toAbsolutePath();
        Files.createDirectories(storage.resolve("tenants"));
        Files.createDirectories(outside);
        Files.createSymbolicLink(storage.resolve("tenants/t_default"), outside);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                storage, tempDir.resolve("dsh-home").toAbsolutePath(), false);

        assertThatThrownBy(() -> files.provision(location(storage)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("符号链接");
    }

    @Test
    void chownFailureIsFailClosed() throws Exception {
        assumeTrue(((Number) Files.getAttribute(tempDir, "unix:uid")).intValue() != 0,
                "root 下 chown 会成功");
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, true);

        assertThatThrownBy(() -> files.provision(location(storage)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("无法建立文件隔离");
    }

    @Test
    void rejectsPathOutsideStorageRoot() {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path root = tempDir.resolve("elsewhere/principals/p_1").toAbsolutePath();
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(
                storage, tempDir.resolve("dsh-home").toAbsolutePath(), false);
        RuntimeLocation location = new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"), root.resolve("sessions"), root.resolve("tmp"),
                root.resolve("home"), root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("越界");
    }

    private static RuntimeLocation location(Path storage) {
        Path root = storage.resolve("tenants/t_default/principals/p_1").toAbsolutePath();
        return new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"), root.resolve("sessions"), root.resolve("tmp"),
                root.resolve("home"), root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }

    private static java.util.Set<java.nio.file.attribute.PosixFilePermission> perms(Path path)
            throws Exception {
        return Files.getPosixFilePermissions(path);
    }
}
