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

import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.WorkspaceFiles;
import io.github.grandtheory.moss.domain.Workspace;

/**
 * 每 Principal 的 POSIX 文件边界。
 *
 * <p>目录权限由网关设置，owner 由 {@code chown} 切到 Principal UID；
 * 任何一步失败都抛异常，调用方不得启动 Runtime。
 */
public final class PosixWorkspaceFiles implements WorkspaceFiles {

    private static final Set<PosixFilePermission> DIR_700 =
            PosixFilePermissions.fromString("rwx------");
    private static final Set<PosixFilePermission> DIR_711 =
            PosixFilePermissions.fromString("rwx--x--x");
    private static final Set<PosixFilePermission> FILE_600 =
            PosixFilePermissions.fromString("rw-------");
    private static final List<String> PRIVATE_DIRS =
            List.of("workspace", "sessions", "storages", "tmp", "home", ".dsh-home");

    private final Path storageRoot;
    private final Path sharedDshHome;
    private final boolean enforceOwnership;

    public PosixWorkspaceFiles(Path storageRoot, Path sharedDshHome, boolean enforceOwnership) {
        if (storageRoot == null || !storageRoot.isAbsolute()) {
            throw new IllegalArgumentException("storageRoot 必须是绝对路径");
        }
        if (sharedDshHome == null || !sharedDshHome.isAbsolute()) {
            throw new IllegalArgumentException("sharedDshHome 必须是绝对路径");
        }
        this.storageRoot = storageRoot.normalize();
        this.sharedDshHome = sharedDshHome.normalize();
        this.enforceOwnership = enforceOwnership;
    }

    @Override
    public void provision(RuntimeLocation location) {
        ensureStorageRoot();
        Path root = location.principalRoot().normalize();
        Path expected = storageRoot.resolve(
                Workspace.relativePathFor(
                        location.tenantId(), location.principalId())).normalize();
        if (!root.startsWith(storageRoot) || root.equals(storageRoot)) {
            throw new IllegalStateException("Principal 根越界: " + root);
        }
        if (!root.equals(expected)) {
            throw new IllegalStateException("Principal 根与归属不一致: " + root);
        }
        requireNoSymlinkComponents(root);

        Path principals = root.getParent();
        ensureDirectory(principals, DIR_711);
        ensureDirectory(root, DIR_700);
        for (String name : PRIVATE_DIRS) {
            ensureDirectory(root.resolve(name), DIR_700);
        }
        ensureDirectory(location.dshHome().resolve("npm-cache"), DIR_700);
        linkSharedProfiles(location);
        secureUserEnv(location);
        requireResolvedWithinStorage(root);

        if (enforceOwnership) {
            chownRecursively(root, location.osUid());
        }
    }

    private void ensureStorageRoot() {
        try {
            if (!Files.exists(storageRoot, LinkOption.NOFOLLOW_LINKS)) {
                Files.createDirectories(storageRoot);
                Files.setPosixFilePermissions(storageRoot, DIR_711);
            }
            if (Files.isSymbolicLink(storageRoot)) {
                throw new IllegalStateException("storage.root 不能是符号链接: " + storageRoot);
            }
            if (!Files.isDirectory(storageRoot, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("storage.root 不是目录: " + storageRoot);
            }
            int owner = ((Number) Files.getAttribute(storageRoot, "unix:uid")).intValue();
            if (owner != 0 && owner != currentUid()) {
                throw new IllegalStateException(
                        "storage.root 不属于网关或 root: " + storageRoot + " (uid=" + owner + ")");
            }
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(storageRoot);
            if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                    || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                throw new IllegalStateException(
                        "storage.root 不能对 group/other 可写: " + storageRoot);
            }
            if (enforceOwnership) {
                Files.setPosixFilePermissions(storageRoot, DIR_711);
            }
            validateAncestors(storageRoot.toRealPath());
        } catch (IOException failure) {
            throw new IllegalStateException("无法校验 storage.root: " + storageRoot, failure);
        }
    }

    /**
     * 从根到 storage.root 逐级确认没有 group/other 可写且无 sticky 的可替换祖先。
     *
     * <p>只检查直接父目录会留下“上层可写目录被改名/换成符号链接”的窗口；
     * 这里对真实路径的每一级都查。仍不能消除检查与使用之间的竞态，
     * 但把可替换面收窄到需要 root 授权的祖先。
     */
    private void validateAncestors(Path real) throws IOException {
        int gatewayUid = currentUid();
        Path current = real.getRoot();
        for (Path segment : real) {
            current = current.resolve(segment);
            int owner = ((Number) Files.getAttribute(current, "unix:uid")).intValue();
            if (owner != 0 && owner != gatewayUid) {
                throw new IllegalStateException(
                        "storage.root 的祖先不属于网关或 root: " + current + " (uid=" + owner + ")");
            }
            int mode = ((Number) Files.getAttribute(current, "unix:mode")).intValue();
            boolean sticky = (mode & 01000) != 0;
            boolean writable = (mode & 0022) != 0;
            if (writable && !sticky) {
                throw new IllegalStateException(
                        "storage.root 的祖先对 group/other 可写且无 sticky: " + current);
            }
        }
    }

    /** chown/写 patch 前再确认 Principal 根的真实位置仍落在 storage.root 实路径下。 */
    private void requireResolvedWithinStorage(Path root) {
        try {
            Path realStorage = storageRoot.toRealPath();
            Path expected = realStorage.resolve(storageRoot.relativize(root)).normalize();
            if (!root.toRealPath().equals(expected)) {
                throw new IllegalStateException("Principal 根的真实路径已偏离 storage.root: " + root);
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法校验 Principal 根的真实路径: " + root, failure);
        }
    }

    private static int currentUid() throws IOException {
        Path probe = Files.createTempFile("moss-storage-", ".probe");
        try {
            return ((Number) Files.getAttribute(probe, "unix:uid")).intValue();
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    private void requireNoSymlinkComponents(Path root) {
        Path current = storageRoot;
        for (Path segment : storageRoot.relativize(root)) {
            current = current.resolve(segment);
            if (Files.isSymbolicLink(current)) {
                throw new IllegalStateException("Workspace 路径包含符号链接: " + current);
            }
        }
    }

    private static void ensureDirectory(Path path, Set<PosixFilePermission> permissions) {
        try {
            Files.createDirectories(path);
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("不是目录: " + path);
            }
            Files.setPosixFilePermissions(path, permissions);
        } catch (IOException failure) {
            throw new IllegalStateException("无法建立目录权限: " + path, failure);
        }
    }

    private void linkSharedProfiles(RuntimeLocation location) {
        Path link = location.dshHome().resolve("profiles");
        Path target = sharedDshHome.resolve("profiles");
        try {
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)) {
                if (Files.isSymbolicLink(target)
                        || !Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException("共享 profiles 不是普通目录: " + target);
                }
                int owner = ((Number) Files.getAttribute(target, "unix:uid")).intValue();
                if (owner != 0 && owner != currentUid()) {
                    throw new IllegalStateException(
                            "共享 profiles 不能属于 Principal 或其他非网关 UID: "
                                    + target + " (uid=" + owner + ")");
                }
                Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(target);
                if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                        || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
                    throw new IllegalStateException(
                            "共享 profiles 不能对 group/other 可写: " + target);
                }
            }
            if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                if (!Files.isSymbolicLink(link)) {
                    throw new IllegalStateException("profiles 已存在且不是符号链接: " + link);
                }
                if (!Files.readSymbolicLink(link).equals(target)) {
                    throw new IllegalStateException("profiles 指向了非共享目录: " + link);
                }
                return;
            }
            Files.createSymbolicLink(link, target);
        } catch (IOException failure) {
            throw new IllegalStateException("无法链接共享 profiles: " + link, failure);
        }
    }

    private static void secureUserEnv(RuntimeLocation location) {
        Path env = location.workspaceRoot().resolve(".env");
        try {
            if (!Files.exists(env, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (Files.isSymbolicLink(env) || !Files.isRegularFile(env, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException(".env 必须是普通文件: " + env);
            }
            Files.setPosixFilePermissions(env, FILE_600);
        } catch (IOException failure) {
            throw new IllegalStateException("无法设置 .env 权限: " + env, failure);
        }
    }

    private static void chownRecursively(Path root, int osUid) {
        List<String> command = List.of(
                "chown", "-R", "-h", osUid + ":" + osUid, root.toString());
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
            int code = process.waitFor();
            if (code != 0) {
                throw new IllegalStateException(
                        "无法建立文件隔离：chown 失败（exit=" + code + "）: " + output.strip());
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法建立文件隔离：chown 不可用", failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("无法建立文件隔离：chown 被中断", interrupted);
        }
    }
}
