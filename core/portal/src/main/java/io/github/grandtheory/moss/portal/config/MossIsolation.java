package io.github.grandtheory.moss.portal.config;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Set;

import io.github.grandtheory.moss.adapter.dsh.SetprivLauncher;
import io.github.grandtheory.moss.harness.MossConfig;

/**
 * 生产隔离的前置校验：任何一条不满足都拒绝启动，不降级为同 UID。
 *
 * <p>每个 Principal 的实际边界仍由 {@code SetprivLauncher} 与
 * {@code PosixWorkspaceFiles} 在启动 host 时再次验证；这里只把“部署缺件”
 * 提前到 portal 启动阶段，避免带病运行到第一次登录。
 */
final class MossIsolation {

    private MossIsolation() {
    }

    static void requireReady(MossConfig config, String profile) {
        if (!config.enforceIsolation()) {
            return;
        }
        if (!SetprivLauncher.isAvailable()) {
            throw new IllegalStateException(
                    "moss portal: file-isolation=required 但 setpriv 不在 PATH 上；"
                            + "拒绝以同 UID 降级启动");
        }
        if (!SetprivLauncher.commandAvailable("chown")) {
            throw new IllegalStateException(
                    "moss portal: file-isolation=required 但 chown 不在 PATH 上；"
                            + "无法把 Principal 目录切给对应 UID");
        }
        int uid;
        try {
            uid = SetprivLauncher.currentUid();
        } catch (IOException failure) {
            throw new IllegalStateException(
                    "moss portal: 无法读取当前 UID，不能确认隔离边界", failure);
        }
        if (uid >= SetprivLauncher.MIN_PRINCIPAL_UID) {
            throw new IllegalStateException(
                    "moss portal: 当前进程 UID=" + uid
                            + " 落在 Principal 区间（>=" + SetprivLauncher.MIN_PRINCIPAL_UID
                            + "）；隔离要求 portal 以系统用户运行");
        }
        Path sharedProfiles = config.dsh().baseHome().resolve("profiles");
        if (!Files.isDirectory(sharedProfiles) || !Files.isReadable(sharedProfiles)) {
            throw new IllegalStateException(
                    "moss portal: 共享 profile 目录不存在或不可读: " + sharedProfiles
                            + "（先运行 deploy/online/bootstrap.sh 预热 profile）");
        }
        Path profileDir = sharedProfiles.resolve(profile);
        if (!Files.isDirectory(profileDir) || !Files.isReadable(profileDir)) {
            throw new IllegalStateException(
                    "moss portal: 共享 profile '" + profile + "' 不存在或不可读: " + profileDir);
        }
        // Principal UID 不是 owner；目录必须对 other 可进入，否则 portal 能启动、
        // 每个 Host 却在 exec 时 EACCES。
        requireWorldTraversable(sharedProfiles, "共享 profiles");
        requireWorldTraversable(profileDir, "共享 profile '" + profile + "'");
        Path marker = profileDir.resolve(
                io.github.grandtheory.moss.harness.DshWebHost.PREWARMED_MARKER);
        if (!Files.isRegularFile(marker)) {
            throw new IllegalStateException(
                    "moss portal: 共享 profile 缺少预热标记 " + marker
                            + "；portal 以非 root 运行，不能自行安装");
        }
        Path packageJson = profileDir.resolve("package.json");
        Path depsMarker = profileDir.resolve(
                io.github.grandtheory.moss.harness.DshWebHost.DEPS_MARKER);
        if (!Files.isRegularFile(packageJson) || !Files.isRegularFile(depsMarker)) {
            throw new IllegalStateException(
                    "moss portal: 共享 profile 的依赖标记缺失: " + depsMarker);
        }
        try {
            String recorded = Files.readString(depsMarker).strip();
            String actual = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256")
                            .digest(Files.readAllBytes(packageJson)));
            if (!actual.equals(recorded)) {
                throw new IllegalStateException(
                        "moss portal: 共享 profile 的依赖与 package.json 不一致；"
                                + "先重跑 deploy/online/bootstrap.sh");
            }
        } catch (IOException failure) {
            throw new IllegalStateException(
                    "moss portal: 无法校验共享 profile 的依赖标记", failure);
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 不可用", impossible);
        }
    }

    private static void requireWorldTraversable(Path path, String what) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            if (!permissions.contains(PosixFilePermission.OTHERS_READ)
                    || !permissions.contains(PosixFilePermission.OTHERS_EXECUTE)) {
                throw new IllegalStateException(
                        "moss portal: " + what + " 必须对 other 可读可进入: " + path);
            }
        } catch (IOException failure) {
            throw new IllegalStateException(
                    "moss portal: 无法读取 " + what + " 的权限: " + path, failure);
        }
    }
}
