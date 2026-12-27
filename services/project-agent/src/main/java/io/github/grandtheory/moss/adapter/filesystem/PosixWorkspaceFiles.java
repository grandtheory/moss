package io.github.grandtheory.moss.adapter.filesystem;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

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
    private static final Set<PosixFilePermission> DIR_755 =
            PosixFilePermissions.fromString("rwxr-xr-x");
    private static final Set<PosixFilePermission> FILE_600 =
            PosixFilePermissions.fromString("rw-------");
    private static final List<String> PRIVATE_DIRS =
            List.of(Workspace.RUNTIME_DIR, "sessions", "storages", "tmp", "home", ".dsh-home");
    private static final String CORDIS_PATCH = "cordis.patch.yml";
    private static final String CORDIS_PATCH_BASE = ".moss-cordis-patch.base.yml";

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
        // DSH 的附件库在持久化前会对 Principal 家目录的每一级祖先做
        // open(O_RDONLY) + fsync；0711 只给穿越、不给读，Principal UID 会在
        // open(principals) 处 EACCES。中间层改为 0755 只暴露 tenant/principal
        // 目录名；每个 Principal 的根仍是 0700，文件边界不变。
        ensureDirectory(principals.getParent().getParent(), DIR_755);
        ensureDirectory(principals.getParent(), DIR_755);
        ensureDirectory(principals, DIR_755);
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
                Files.setPosixFilePermissions(storageRoot, DIR_755);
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
                Files.setPosixFilePermissions(storageRoot, DIR_755);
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
        Path profilesDir = location.dshHome().resolve("profiles");
        Path sharedProfiles = sharedDshHome.resolve("profiles");
        try {
            validateSharedProfiles(sharedProfiles);
            // DSH rewrites the profile's cordis.yml on every boot, and its
            // settings editor atomically replaces cordis.patch.yml instead of
            // writing through a symlink. A symlink to the read-only shared
            // profile would fail with EROFS, so each Principal gets a small
            // writable overlay: cordis.yml, cordis.patch.yml (plus its baseline)
            // and .plugin-manager are real, everything else links to the shared
            // read-only profile. The v12 symlink layout is migrated in place.
            if (Files.isSymbolicLink(profilesDir)) {
                Files.delete(profilesDir);
            }
            ensureDirectory(profilesDir, DIR_700);
            if (!Files.isDirectory(profilesDir, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("profiles 不是目录: " + profilesDir);
            }
            requireWithinDshHome(location, profilesDir);
            if (Files.isDirectory(sharedProfiles, LinkOption.NOFOLLOW_LINKS)) {
                try (Stream<Path> profiles = Files.list(sharedProfiles)) {
                    for (Path sharedProfile : profiles.toList()) {
                        if (!Files.isDirectory(sharedProfile, LinkOption.NOFOLLOW_LINKS)) {
                            continue;
                        }
                        overlayProfile(
                                location,
                                profilesDir.resolve(sharedProfile.getFileName().toString()),
                                sharedProfile);
                    }
                }
            }
        } catch (IOException failure) {
            throw new IllegalStateException("无法建立 profile overlay: " + profilesDir, failure);
        }
    }

    private void validateSharedProfiles(Path sharedProfiles) throws IOException {
        if (!Files.exists(sharedProfiles, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (Files.isSymbolicLink(sharedProfiles)
                || !Files.isDirectory(sharedProfiles, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("共享 profiles 不是普通目录: " + sharedProfiles);
        }
        int owner = ((Number) Files.getAttribute(sharedProfiles, "unix:uid")).intValue();
        if (owner != 0 && owner != currentUid()) {
            throw new IllegalStateException(
                    "共享 profiles 不能属于 Principal 或其他非网关 UID: "
                            + sharedProfiles + " (uid=" + owner + ")");
        }
        Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(sharedProfiles);
        if (permissions.contains(PosixFilePermission.GROUP_WRITE)
                || permissions.contains(PosixFilePermission.OTHERS_WRITE)) {
            throw new IllegalStateException(
                    "共享 profiles 不能对 group/other 可写: " + sharedProfiles);
        }
    }

    private void overlayProfile(RuntimeLocation location, Path overlay, Path sharedProfile)
            throws IOException {
        if (Files.exists(overlay, LinkOption.NOFOLLOW_LINKS)
                && (Files.isSymbolicLink(overlay)
                        || !Files.isDirectory(overlay, LinkOption.NOFOLLOW_LINKS))) {
            throw new IllegalStateException("profile overlay 不是真实目录: " + overlay
                    + "；删除该 overlay 目录后由 provision 重建");
        }
        ensureDirectory(overlay, DIR_700);
        requireWithinDshHome(location, overlay);
        Path cordis = overlay.resolve("cordis.yml");
        if (!Files.exists(cordis, LinkOption.NOFOLLOW_LINKS)) {
            // CREATE_NEW + NOFOLLOW 在 open(2) 里原子地建文件：Principal 抢先把
            // cordis.yml 换成符号链接时这里直接失败，而不是把内容写进链接目标。
            // 写完后不再 chmod/truncate 该路径，避免第二次按路径解引用。
            Path sharedCordis = sharedProfile.resolve("cordis.yml");
            byte[] content = Files.isRegularFile(sharedCordis, LinkOption.NOFOLLOW_LINKS)
                    ? Files.readAllBytes(sharedCordis)
                    : new byte[0];
            try (FileChannel channel = FileChannel.open(cordis,
                    Set.of(StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS),
                    PosixFilePermissions.asFileAttribute(FILE_600))) {
                ByteBuffer buffer = ByteBuffer.wrap(content);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
            }
        } else if (Files.isSymbolicLink(cordis)
                || !Files.isRegularFile(cordis, LinkOption.NOFOLLOW_LINKS)) {
            throw new IllegalStateException("profile 的 cordis.yml 必须是普通文件: " + cordis
                    + "；删除该 overlay 目录后由 provision 重建");
        }
        Path pluginManager = overlay.resolve(".plugin-manager");
        if (Files.exists(pluginManager, LinkOption.NOFOLLOW_LINKS)
                && (Files.isSymbolicLink(pluginManager)
                        || !Files.isDirectory(pluginManager, LinkOption.NOFOLLOW_LINKS))) {
            throw new IllegalStateException("profile 的 .plugin-manager 必须是真实目录: "
                    + pluginManager + "；删除该 overlay 目录后由 provision 重建");
        }
        requireWithinDshHome(location, overlay);
        ensureDirectory(pluginManager, DIR_700);
        // Narrow the check/use window: .plugin-manager creation must not have
        // followed a swapped-in symlink at the overlay itself.
        requireWithinDshHome(location, pluginManager);
        Path sharedPatch = sharedProfile.resolve(CORDIS_PATCH);
        if (Files.exists(sharedPatch, LinkOption.NOFOLLOW_LINKS)) {
            if (!Files.isRegularFile(sharedPatch, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException(
                        "共享 profile 的 cordis.patch.yml 必须是普通文件: " + sharedPatch);
            }
            reconcileCordisPatch(location, overlay, sharedPatch);
        } else {
            for (String name : new String[]{CORDIS_PATCH, CORDIS_PATCH_BASE}) {
                Path stale = overlay.resolve(name);
                if (Files.exists(stale, LinkOption.NOFOLLOW_LINKS)) {
                    throw new IllegalStateException(
                            "共享 profile 缺少 cordis.patch.yml，overlay 存在旧条目或基线: "
                                    + stale + "；删除该 overlay 目录后由 provision 重建");
                }
            }
        }
        try (Stream<Path> entries = Files.list(sharedProfile)) {
            for (Path entry : entries.toList()) {
                String name = entry.getFileName().toString();
                if (name.equals("cordis.yml") || name.equals(".plugin-manager")
                        || name.equals(CORDIS_PATCH)) {
                    continue;
                }
                requireWithinDshHome(location, overlay);
                Path link = overlay.resolve(name);
                if (Files.exists(link, LinkOption.NOFOLLOW_LINKS)) {
                    if (!Files.isSymbolicLink(link) || !linksTo(link, entry)) {
                        throw new IllegalStateException("profile overlay 条目异常: " + link
                                + "；删除该 overlay 目录后由 provision 重建");
                    }
                    continue;
                }
                Files.createSymbolicLink(link, entry);
            }
        }
    }

    /**
     * DSH 设置页保存会把 {@code cordis.patch.yml} 整体重写成新的普通文件，
     * 原子替换符号链接；所以这里让它成为 Principal 可写副本，并保存共享版本
     * 基线做三方合并：用户改过的条目保留，其余条目跟随共享 profile 升级。
     * 旧布局的符号链接直接迁移成副本。
     */
    private void reconcileCordisPatch(RuntimeLocation location, Path overlay, Path sharedPatch)
            throws IOException {
        String sharedContent = readSharedPatch(sharedPatch);
        requireWithinDshHome(location, overlay);
        String profileName = overlay.getFileName().toString();
        Path patchPath = overlay.resolve(CORDIS_PATCH);
        Path basePath = overlay.resolve(CORDIS_PATCH_BASE);
        try (OverlayDir dir = OverlayDir.open(location.principalRoot(), profileName)) {
            OverlayDir.Kind patchKind = dir.kind(CORDIS_PATCH);
            OverlayDir.Kind baseKind = dir.kind(CORDIS_PATCH_BASE);
            if (baseKind == OverlayDir.Kind.OTHER) {
                throw new IllegalStateException(
                        "profile 的 cordis.patch.yml 基线必须是普通文件: " + basePath
                                + "；删除该 overlay 目录后由 provision 重建");
            }
            if (patchKind == OverlayDir.Kind.SYMLINK) {
                if (!linksTo(patchPath, sharedPatch)) {
                    throw new IllegalStateException("profile overlay 条目异常: " + patchPath
                            + "；删除该 overlay 目录后由 provision 重建");
                }
                dir.writeAtomic(CORDIS_PATCH, sharedContent);
                dir.writeAtomic(CORDIS_PATCH_BASE, sharedContent);
                return;
            }
            if (patchKind == OverlayDir.Kind.OTHER) {
                throw new IllegalStateException(
                        "profile 的 cordis.patch.yml 必须是普通文件: " + patchPath
                                + "；删除该 overlay 目录后由 provision 重建");
            }
            if (patchKind == OverlayDir.Kind.MISSING) {
                dir.writeAtomic(CORDIS_PATCH, sharedContent);
                dir.writeAtomic(CORDIS_PATCH_BASE, sharedContent);
                return;
            }
            String baseContent;
            boolean baseNeedsWrite;
            if (baseKind == OverlayDir.Kind.REGULAR) {
                baseContent = dir.readRegular(CORDIS_PATCH_BASE, OverlayDir.MAX_PATCH_BYTES);
                baseNeedsWrite = !sharedContent.equals(baseContent)
                        || !dir.hasPermissions(CORDIS_PATCH_BASE, FILE_600);
            } else {
                // 迁移前没有基线（或基线被换成符号链接）：保守以当前共享版本为
                // 基线，用户副本中与共享不同的条目按用户修改保留。
                baseContent = sharedContent;
                baseNeedsWrite = true;
            }
            for (int attempt = 0; ; attempt++) {
                String userContent = dir.readRegular(CORDIS_PATCH, OverlayDir.MAX_PATCH_BYTES);
                String merged = CordisPatchMerge.merge(baseContent, userContent, sharedContent);
                if (merged.isBlank()) {
                    throw new IllegalStateException(
                            "合并后的 profile cordis.patch.yml 为空: " + patchPath
                                    + "；删除该 overlay 目录后由 provision 重建");
                }
                if (merged.getBytes(StandardCharsets.UTF_8).length
                        > OverlayDir.MAX_PATCH_BYTES) {
                    throw new IllegalStateException(
                            "合并后的 profile cordis.patch.yml 过大: " + patchPath
                                    + "；删除该 overlay 目录后由 provision 重建");
                }
                boolean needsWrite = !merged.equals(userContent)
                        || !dir.hasPermissions(CORDIS_PATCH, FILE_600);
                if (!needsWrite) {
                    break;
                }
                // DSH 可能在门户运行期间并发保存设置：写入前重读一次，内容变了就
                // 用新副本重新合并；重试有上限，避免与持续写入互相追逐。
                boolean stable = attempt >= 2
                        || userContent.equals(
                                dir.readRegular(CORDIS_PATCH, OverlayDir.MAX_PATCH_BYTES));
                if (stable) {
                    dir.writeAtomic(CORDIS_PATCH, merged);
                    break;
                }
            }
            if (baseNeedsWrite) {
                dir.writeAtomic(CORDIS_PATCH_BASE, sharedContent);
            }
        }
    }

    private static String readSharedPatch(Path sharedPatch) throws IOException {
        if (Files.size(sharedPatch) > OverlayDir.MAX_PATCH_BYTES) {
            throw new IllegalStateException(
                    "共享 profile 的 cordis.patch.yml 过大: " + sharedPatch);
        }
        String content = Files.readString(sharedPatch, StandardCharsets.UTF_8);
        CordisPatchMerge.validateShared(content);
        return content;
    }

    /**
     * overlay 的真实路径必须仍在 Principal 的 {@code .dsh-home} 下。Java 没有
     * openat 级别的一体化封装，这里只能缩小“检查后、写入前”的替换窗口；残余
     * TOCTOU 与 storage.root 的祖先校验同一性质。路径式创建操作在窗口内仍可能
     * 被换向其他目录产生副作用后再 fail-closed（见 ADR 0012 后果）。
     */
    private static void requireWithinDshHome(RuntimeLocation location, Path path) {
        try {
            Path realHome = location.dshHome().toRealPath();
            // Anchor .dsh-home itself to the validated Principal root, so a
            // swapped-in .dsh-home symlink cannot redefine "inside".
            Path expectedHome = location.principalRoot().toRealPath().resolve(".dsh-home");
            if (!realHome.equals(expectedHome)) {
                throw new IllegalStateException(
                        "profile overlay 的 .dsh-home 真实路径偏离 Principal: " + realHome);
            }
            Path real = path.toRealPath();
            if (real.equals(realHome) || !real.startsWith(realHome)) {
                throw new IllegalStateException(
                        "profile overlay 的真实路径偏离 .dsh-home: " + path);
            }
        } catch (IOException failure) {
            throw new IllegalStateException(
                    "无法校验 profile overlay 的真实路径: " + path, failure);
        }
    }

    /**
     * 链接必须指向共享 profile 的同一个条目。用 {@code isSameFile} 让内核解析
     * 中间符号链接和 {@code ..}，而不是做纯字面 normalize；解析失败按不匹配处理。
     */
    private static boolean linksTo(Path link, Path target) {
        try {
            return Files.isSameFile(link, target);
        } catch (IOException missing) {
            return false;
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
