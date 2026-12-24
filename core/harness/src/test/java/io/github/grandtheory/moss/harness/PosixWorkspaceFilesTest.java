package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.nio.file.Files;
import java.nio.file.LinkOption;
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
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        RuntimeLocation location = location(storage);

        files.provision(location);

        assertThat(perms(storage)).isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(perms(location.principalRoot().getParent().getParent().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(perms(location.principalRoot().getParent().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThat(perms(location.principalRoot().getParent()))
                .isEqualTo(PosixFilePermissions.fromString("rwxr-xr-x"));
        for (Path path : new Path[]{
                location.principalRoot(), location.workspaceRoot(), location.sessionsRoot(),
                location.principalRoot().resolve("storages"),
                location.tmpRoot(), location.homeRoot(), location.dshHome(),
                location.dshHome().resolve("npm-cache")}) {
            assertThat(perms(path)).isEqualTo(PosixFilePermissions.fromString("rwx------"));
        }
        assertOverlay(location.dshHome().resolve("profiles/moss-web"), sharedProfile);

        files.provision(location);
        assertThat(perms(location.principalRoot()))
                .isEqualTo(PosixFilePermissions.fromString("rwx------"));
        assertOverlay(location.dshHome().resolve("profiles/moss-web"), sharedProfile);
    }

    @Test
    void migratesLegacyProfilesSymlinkToOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        Path sharedProfile = createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        Files.createDirectories(location.dshHome());
        Files.createSymbolicLink(
                location.dshHome().resolve("profiles"), shared.resolve("profiles"));

        new PosixWorkspaceFiles(storage, shared, false).provision(location);

        assertThat(Files.isSymbolicLink(location.dshHome().resolve("profiles"))).isFalse();
        Path overlay = location.dshHome().resolve("profiles/moss-web");
        assertOverlay(overlay, sharedProfile);

        // 手工维护的 overlay 可能用相对链接；同等目标也必须被接受。
        Path nodeModules = overlay.resolve("node_modules");
        Files.delete(nodeModules);
        Files.createSymbolicLink(
                nodeModules, overlay.relativize(sharedProfile.resolve("node_modules")));
        new PosixWorkspaceFiles(storage, shared, false).provision(location);
        assertOverlay(overlay, sharedProfile);
    }

    @Test
    void rejectsSymlinkedCordisInOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path cordis = location.dshHome().resolve("profiles/moss-web/cordis.yml");
        Files.delete(cordis);
        Files.createSymbolicLink(cordis, tempDir.resolve("elsewhere.yml"));

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("cordis.yml 必须是普通文件");
    }

    @Test
    void rejectsRealEntryInOverlay() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, false);
        files.provision(location);

        Path nodeModules = location.dshHome().resolve("profiles/moss-web/node_modules");
        Files.delete(nodeModules);
        Files.createDirectories(nodeModules);

        assertThatThrownBy(() -> files.provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profile overlay 条目异常");
    }

    @Test
    void rejectsProfilesAsRegularFile() throws Exception {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path shared = tempDir.resolve("dsh-home").toAbsolutePath();
        createSharedProfile(shared, "moss-web");
        RuntimeLocation location = location(storage);
        Files.createDirectories(location.dshHome());
        Files.writeString(location.dshHome().resolve("profiles"), "not a directory");

        assertThatThrownBy(() -> new PosixWorkspaceFiles(storage, shared, false)
                .provision(location))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("profiles");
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

    private static Path createSharedProfile(Path shared, String name) throws Exception {
        Path profile = shared.resolve("profiles").resolve(name);
        Files.createDirectories(profile.resolve("node_modules"));
        Files.createDirectories(profile.resolve("plugins"));
        Files.createDirectories(profile.resolve(".plugin-manager"));
        Files.writeString(profile.resolve("cordis.yml"), "root: {}\n");
        Files.writeString(profile.resolve("cordis.patch.yml"), "[]\n");
        Files.writeString(profile.resolve("package.json"), "{}\n");
        return profile;
    }

    private static void assertOverlay(Path overlay, Path sharedProfile) throws Exception {
        assertThat(Files.isSymbolicLink(overlay)).isFalse();
        assertThat(Files.isDirectory(overlay, LinkOption.NOFOLLOW_LINKS)).isTrue();
        Path cordis = overlay.resolve("cordis.yml");
        assertThat(Files.isSymbolicLink(cordis)).isFalse();
        assertThat(Files.isRegularFile(cordis, LinkOption.NOFOLLOW_LINKS)).isTrue();
        assertThat(perms(cordis)).isEqualTo(PosixFilePermissions.fromString("rw-------"));
        assertThat(Files.isWritable(cordis)).isTrue();
        assertThat(Files.isDirectory(
                overlay.resolve(".plugin-manager"), LinkOption.NOFOLLOW_LINKS)).isTrue();
        for (String name : new String[]{"node_modules", "plugins", "package.json", "cordis.patch.yml"}) {
            Path link = overlay.resolve(name);
            assertThat(Files.isSymbolicLink(link)).isTrue();
            Path target = Files.readSymbolicLink(link);
            Path resolved = target.isAbsolute()
                    ? target.normalize()
                    : link.getParent().resolve(target).normalize();
            assertThat(resolved).isEqualTo(sharedProfile.resolve(name));
        }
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
