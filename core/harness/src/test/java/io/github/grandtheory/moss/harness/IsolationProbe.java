package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.grandtheory.moss.adapter.dsh.SetprivLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/**
 * Linux root 下的隔离探针：provision 两个 Principal，验证 owner/mode、Runtime UID
 * 与跨 Principal 的 EACCES。由 {@code scripts/verify-file-isolation.sh} 调用。
 */
public final class IsolationProbe {

    private static final int UID_A = 31001;
    private static final int UID_B = 31002;

    private IsolationProbe() {
    }

    public static void main(String[] args) throws Exception {
        if (!System.getProperty("os.name").toLowerCase().contains("linux")
                || SetprivLauncher.currentUid() != 0) {
            System.out.println("SKIP: 需要 Linux root");
            System.exit(77);
            return;
        }
        if (args.length > 0 && "fail-closed".equals(args[0])) {
            Path storage = Path.of(args[1]).toAbsolutePath();
            Path shared = Path.of(args[2]).toAbsolutePath();
            Files.createDirectories(shared.resolve("profiles"));
            Files.setPosixFilePermissions(shared.resolve("profiles"),
                    PosixFilePermissions.fromString("rwxr-xr-x"));
            RuntimeLocation location = location(storage, "p_fail", UID_A);
            new PosixWorkspaceFiles(storage, shared, true).provision(location);
            // provision 通过后还要证明 setpriv 不可用时启动同样 fail-closed。
            try {
                new SetprivLauncher().start(
                        List.of("/bin/true"), Path.of("/"),
                        Map.of("PATH", System.getenv().getOrDefault("PATH", "")), UID_A);
            } catch (IOException failure) {
                System.err.println(failure.getMessage());
                System.exit(2);
            }
            throw new IllegalStateException("setpriv 不可用时仍然启动成功");
        }
        Path storage = Path.of(args[0]).toAbsolutePath();
        Path shared = Path.of(args[1]).toAbsolutePath();
        Path profiles = shared.resolve("profiles");
        Files.createDirectories(profiles);
        // 显式 755，避免 umask 002 让共享目录变成 group 可写而误报。
        Files.setPosixFilePermissions(profiles,
                PosixFilePermissions.fromString("rwxr-xr-x"));
        Path sharedProfile = profiles.resolve("moss-web");
        Files.createDirectories(sharedProfile.resolve("node_modules"));
        Files.createDirectories(sharedProfile.resolve("plugins"));
        Files.writeString(sharedProfile.resolve("package.json"), "{}\n");
        Files.writeString(sharedProfile.resolve("cordis.yml"), "root: {}\n");
        Files.writeString(sharedProfile.resolve("cordis.patch.yml"), "[]\n");
        RuntimeLocation a = location(storage, "p_a", UID_A);
        RuntimeLocation b = location(storage, "p_b", UID_B);
        PosixWorkspaceFiles files = new PosixWorkspaceFiles(storage, shared, true);
        // 模拟 v3 遗留：目录 owner 是 root、mode 755，sessions 下已有文件。
        Files.createDirectories(a.workspaceRoot());
        Files.createDirectories(a.sessionsRoot());
        Files.writeString(a.sessionsRoot().resolve("old.jsonl"), "old");
        Files.setPosixFilePermissions(a.workspaceRoot(),
                java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x"));

        files.provision(a);
        Path overlay = a.dshHome().resolve("profiles/moss-web");
        require(!Files.isSymbolicLink(overlay)
                        && Files.isDirectory(overlay, LinkOption.NOFOLLOW_LINKS),
                "profile overlay 不是真实目录");
        require(uidOf(overlay) == UID_A, "profile overlay owner 不是 " + UID_A);
        require(modeOf(overlay).equals("rwx------"), "profile overlay 不是 700");
        Path overlayCordis = overlay.resolve("cordis.yml");
        require(!Files.isSymbolicLink(overlayCordis)
                        && Files.isRegularFile(overlayCordis, LinkOption.NOFOLLOW_LINKS),
                "cordis.yml 不是普通文件");
        require(uidOf(overlayCordis) == UID_A, "cordis.yml owner 不是 " + UID_A);
        require(modeOf(overlayCordis).equals("rw-------"), "cordis.yml 不是 600");
        Path overlayPatch = overlay.resolve("cordis.patch.yml");
        require(!Files.isSymbolicLink(overlayPatch)
                        && Files.isRegularFile(overlayPatch, LinkOption.NOFOLLOW_LINKS),
                "cordis.patch.yml 不是普通文件");
        require(uidOf(overlayPatch) == UID_A, "cordis.patch.yml owner 不是 " + UID_A);
        require(modeOf(overlayPatch).equals("rw-------"), "cordis.patch.yml 不是 600");
        Path overlayPatchBase = overlay.resolve(".moss-cordis-patch.base.yml");
        require(!Files.isSymbolicLink(overlayPatchBase)
                        && Files.isRegularFile(overlayPatchBase, LinkOption.NOFOLLOW_LINKS),
                "cordis.patch.yml 基线不是普通文件");
        require(uidOf(overlayPatchBase) == UID_A, "cordis.patch.yml 基线 owner 不是 " + UID_A);
        require(modeOf(overlayPatchBase).equals("rw-------"), "cordis.patch.yml 基线不是 600");
        require(uidOf(overlay.resolve(".plugin-manager")) == UID_A,
                ".plugin-manager owner 不是 " + UID_A);
        require(Files.isSymbolicLink(overlay.resolve("node_modules"))
                        && Files.readSymbolicLink(overlay.resolve("node_modules"))
                                .equals(sharedProfile.resolve("node_modules")),
                "node_modules 没有链接到共享 profile");
        require(uidOf(sharedProfile.resolve("package.json")) == 0,
                "chown 跟随了共享 profile 的符号链接");
        require(modeOf(sharedProfile.resolve("package.json")).equals("rw-r--r--"),
                "共享 profile 权限被改动");
        Map<Path, String> first = snapshot(a);
        files.provision(b);
        files.provision(a);
        require(first.equals(snapshot(a)), "第二次 provision 改动了目录 owner/mode");

        require(uidOf(a.principalRoot()) == UID_A, "A owner 不是 " + UID_A);
        require(uidOf(b.principalRoot()) == UID_B, "B owner 不是 " + UID_B);
        require(modeOf(a.principalRoot().getParent()).equals("rwxr-xr-x"),
                "principals 不是 755");
        for (Path path : List.of(
                a.principalRoot(), a.workspaceRoot(), a.sessionsRoot(),
                a.principalRoot().resolve("storages"), a.tmpRoot(),
                a.homeRoot(), a.dshHome(), a.dshHome().resolve("npm-cache"))) {
            require(modeOf(path).equals("rwx------"), path + " 不是 700");
            require(uidOf(path) == UID_A, path + " owner 不是 " + UID_A);
        }

        require(runAs(UID_A, "/usr/bin/touch", a.workspaceRoot().resolve("a.txt").toString())
                == 0, "A 不能写自己的 workspace");
        require(runAs(UID_B, "/usr/bin/touch", b.workspaceRoot().resolve("b.txt").toString())
                == 0, "B 不能写自己的 workspace");
        require(runAs(UID_A, "/bin/cat", a.workspaceRoot().resolve("a.txt").toString())
                == 0, "A 不能读自己的文件");
        requireDenied(UID_A, "/bin/cat", b.workspaceRoot().resolve("b.txt").toString(),
                "A 读到了 B 的文件");
        requireDenied(UID_A, "/bin/ls", b.workspaceRoot().toString(),
                "A 列出了 B 的目录");
        requireDenied(UID_A, "/usr/bin/touch", b.dshHome().resolve("x").toString(),
                "A 写到了 B 的 DSH_HOME");
        requireDenied(UID_A, "/usr/bin/touch", shared.resolve("profiles/x").toString(),
                "A 写到了共享 profiles");
        require(uidOf(a.sessionsRoot().resolve("old.jsonl")) == UID_A,
                "旧 sessions 文件没有 chown 到 " + UID_A);
        Path userEnv = a.workspaceRoot().resolve(".env");
        require(runAs(UID_A, "/usr/bin/touch", userEnv.toString()) == 0,
                "A 不能创建自己的 .env");
        files.provision(a);
        require(uidOf(userEnv) == UID_A, ".env owner 不是 " + UID_A);
        require(modeOf(userEnv).equals("rw-------"), ".env 不是 600");

        String actualUid = runCapture(UID_A, "/usr/bin/id", "-u").strip();
        require(actualUid.equals(String.valueOf(UID_A)),
                "Runtime UID 是 " + actualUid + "，不是 " + UID_A);

        chown(profiles, UID_A);
        boolean rejected = false;
        try {
            files.provision(a);
        } catch (IllegalStateException expected) {
            rejected = expected.getMessage().contains("共享 profiles");
        } finally {
            chown(profiles, 0);
        }
        require(rejected, "共享 profiles 属于 Principal UID 时仍然通过");

        verifyHarnessRequired(storage.getParent(), shared);

        System.out.println("OK: owner/mode/uid/eacces");
        System.out.println("OK: harness-required");
    }

    /**
     * 走 MossHarness 的生产装配（required → SetprivLauncher），用脚本化命令报告 UID。
     * 脚本不是 DSH 协议实现，turn 必然失败；但子进程身份与 owner 已可验证。
     */
    private static void verifyHarnessRequired(Path scratch, Path shared) throws Exception {
        Path harnessStorage = scratch.resolve(
                "harness-storage-" + ProcessHandle.current().pid());
        Path script = scratch.resolve("uid-probe.sh");
        Files.writeString(script, "#!/bin/sh\nid -u > \"$HOME/uid.txt\"\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwxr-xr-x"));

        int code;
        try {
            code = MossHarness.run(new String[]{
                    "--account", "acct_probe",
                    "--storage-root", harnessStorage.toString(),
                    "--dsh-home", shared.toString(),
                    "--dsh-command", script.toString(),
                    "--file-isolation", "required",
                    "hello"}, Map.of());
        } catch (RuntimeException expected) {
            code = 1;
        }
        require(code != 0, "脚本 DSH 提前退出时 turn 意外成功");

        Path uidFile;
        try (var walk = Files.walk(harnessStorage)) {
            uidFile = walk.filter(path -> "uid.txt".equals(path.getFileName().toString()))
                    .findFirst()
                    .orElseThrow(() -> new IllegalStateException(
                            "required 启动没有以 Principal UID 运行脚本"));
        }
        int runtimeUid = Integer.parseInt(Files.readString(uidFile).strip());
        require(runtimeUid >= 30000, "Runtime UID 低于 30000: " + runtimeUid);
        require(runtimeUid != SetprivLauncher.currentUid(),
                "Runtime UID 与网关 UID 相同: " + runtimeUid);
        Path principal = uidFile.getParent().getParent();
        require(uidOf(principal.resolve("workspace")) == runtimeUid,
                "workspace owner 不是 Runtime UID " + runtimeUid);
        Path patch = principal.resolve("session-root.patch.yml");
        require(modeOf(patch).equals("rw-r--r--"), "patch 不是 644");
    }

    private static Map<Path, String> snapshot(RuntimeLocation location) throws Exception {
        List<Path> paths = new ArrayList<>(List.of(
                location.principalRoot().getParent(), location.principalRoot(),
                location.workspaceRoot(), location.sessionsRoot(),
                location.principalRoot().resolve("storages"),
                location.tmpRoot(), location.homeRoot(), location.dshHome(),
                location.dshHome().resolve("npm-cache"),
                location.dshHome().resolve("profiles/moss-web"),
                location.dshHome().resolve("profiles/moss-web/cordis.patch.yml"),
                location.dshHome().resolve("profiles/moss-web/.moss-cordis-patch.base.yml"),
                location.sessionsRoot().resolve("old.jsonl")));
        Map<Path, String> state = new LinkedHashMap<>();
        for (Path path : paths) {
            state.put(path, uidOf(path) + ":" + modeOf(path));
        }
        return state;
    }

    private static void chown(Path path, int uid) throws Exception {
        Process process = new ProcessBuilder(
                "chown", uid + ":" + uid, path.toString()).start();
        require(process.waitFor() == 0, "chown " + uid + " " + path + " 失败");
    }

    private static RuntimeLocation location(Path storage, String principalId, int uid) {
        Path root = storage.resolve("tenants/t_default/principals/" + principalId).toAbsolutePath();
        return new RuntimeLocation(
                "t_default", principalId, "ws_" + principalId, uid, root,
                root.resolve("workspace"), root.resolve("sessions"), root.resolve("tmp"),
                root.resolve("home"), root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }

    private static int runAs(int uid, String... command) throws Exception {
        Process process = new SetprivLauncher().start(
                List.of(command), Path.of("/"), Map.of("PATH", "/usr/bin:/bin"), uid);
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        int code = process.waitFor();
        if (code != 0) {
            System.err.println("runAs " + uid + " " + List.of(command)
                    + " exit=" + code + " out=" + output + " err=" + error);
        }
        return code;
    }

    private static void requireDenied(int uid, String... command) throws Exception {
        Process process = new SetprivLauncher().start(
                List.of(command), Path.of("/"), Map.of("PATH", "/usr/bin:/bin"), uid);
        String error = new String(process.getErrorStream().readAllBytes(), StandardCharsets.UTF_8);
        process.getInputStream().readAllBytes();
        int code = process.waitFor();
        require(code != 0, "跨 Principal 命令意外成功: " + List.of(command));
        require(error.toLowerCase().contains("permission denied"),
                "跨 Principal 失败不是 EACCES: " + List.of(command) + " stderr=" + error);
    }

    private static String runCapture(int uid, String... command) throws Exception {
        Process process = new SetprivLauncher().start(
                List.of(command), Path.of("/"), Map.of("PATH", "/usr/bin:/bin"), uid);
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        process.getErrorStream().readAllBytes();
        process.waitFor();
        return output;
    }

    private static int uidOf(Path path) throws Exception {
        Object uid = Files.getAttribute(path, "unix:uid");
        return ((Number) uid).intValue();
    }

    private static String modeOf(Path path) throws Exception {
        return java.nio.file.attribute.PosixFilePermissions.toString(
                Files.getPosixFilePermissions(path));
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new IllegalStateException(message);
        }
    }
}
