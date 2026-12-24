package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 用 util-linux 的 {@code setpriv} 以 Principal UID 启动 DSH。
 *
 * <p>UID/GID 都用数字，不要求 /etc/passwd 条目；setpriv 缺失或切换失败时
 * 由 ProcessBuilder 抛 IOException，调用方 fail-closed。
 *
 * <p>非 0 到非 0 的 UID 切换不会清 capabilities，ambient caps 会被 exec 继承。
 * portal 带着 {@code CAP_DAC_OVERRIDE}/{@code CAP_CHOWN}/{@code CAP_KILL} 运行，
 * 因此必须显式 {@code --inh-caps=-all --ambient-caps=-all}，否则 Principal 的
 * DSH 子进程能绕过 POSIX 边界。
 *
 * <p>可用时还会把子进程放入按 Principal UID 隔离的 cgroup v2 内存限额里，
 * 见 {@link HostCgroup}；未配置 {@code MOSS_HOST_CGROUP_ROOT} 时不启用。
 */
public final class SetprivLauncher implements DshProcessLauncher {

    /** 与 v3 的 principal_uid_seq 对齐，防止误用系统低 UID。 */
    public static final int MIN_PRINCIPAL_UID = 30000;

    private static final Logger log = LoggerFactory.getLogger(SetprivLauncher.class);

    private final HostCgroup cgroup;

    public SetprivLauncher() {
        this(HostCgroup.fromEnvironment(System.getenv()));
    }

    SetprivLauncher(HostCgroup cgroup) {
        this.cgroup = cgroup;
    }

    @Override
    public Process start(List<String> command, Path cwd,
                          Map<String, String> environment, int osUid) throws IOException {
        ensureDistinctFromCurrent(osUid);
        List<String> wrapped = wrap(command, osUid);
        Path cgroupLease = null;
        if (cgroup.enabled()) {
            try {
                cgroupLease = cgroup.acquire(osUid);
            } catch (IOException failure) {
                throw new IOException(
                        "无法建立内存限额：Host cgroup 准备失败（uid=" + osUid + "）", failure);
            }
            wrapped = HostCgroup.wrap(cgroupLease.resolve("cgroup.procs"), wrapped);
            log.info("Host cgroup ready uid={} {} path={}", osUid, cgroup, cgroupLease);
        }
        try {
            Process process = Launchers.start(wrapped, cwd, environment);
            if (cgroupLease != null) {
                int uid = osUid;
                Path lease = cgroupLease;
                process.onExit().thenRun(() -> cgroup.release(uid, lease));
            }
            return process;
        } catch (IOException failure) {
            if (cgroupLease != null) {
                cgroup.release(osUid, cgroupLease);
            }
            throw new IOException(
                    "无法建立文件隔离：setpriv 启动失败（uid=" + osUid + "）", failure);
        }
    }

    public static void ensureDistinctFromCurrent(int osUid) throws IOException {
        if (currentUid() == osUid) {
            throw new IllegalArgumentException(
                    "无法建立文件隔离：Principal UID 与网关 UID 相同（" + osUid + "）");
        }
    }

    public static int currentUid() throws IOException {
        Path probe = Files.createTempFile("moss-uid-", ".probe");
        try {
            return ((Number) Files.getAttribute(probe, "unix:uid")).intValue();
        } finally {
            Files.deleteIfExists(probe);
        }
    }

    /** {@code setpriv} 是否在 PATH 上；部署单元启动前用它做 fail-closed 校验。 */
    public static boolean isAvailable() {
        return onPath("setpriv");
    }

    /** {@code chown} 是否在 PATH 上；{@code PosixWorkspaceFiles} 用它切目录属主。 */
    public static boolean commandAvailable(String command) {
        return onPath(command);
    }

    private static boolean onPath(String command) {
        String path = System.getenv("PATH");
        if (path == null || path.isBlank()) {
            return false;
        }
        for (String entry : path.split(java.io.File.pathSeparator)) {
            // Relative or empty entries resolve against the current directory;
            // a planted ./setpriv must not satisfy this check.
            if (entry.isBlank() || !Path.of(entry).isAbsolute()) {
                continue;
            }
            Path candidate = Path.of(entry, command);
            if (Files.isRegularFile(candidate) && Files.isExecutable(candidate)) {
                return true;
            }
        }
        return false;
    }

    public static List<String> wrap(List<String> command, int osUid) {
        if (osUid < MIN_PRINCIPAL_UID) {
            throw new IllegalArgumentException(
                    "Principal UID 必须 >= " + MIN_PRINCIPAL_UID + ": " + osUid);
        }
        List<String> wrapped = new ArrayList<>(List.of(
                "setpriv",
                "--reuid=" + osUid,
                "--regid=" + osUid,
                "--clear-groups",
                "--inh-caps=-all",
                "--ambient-caps=-all",
                "--"));
        wrapped.addAll(command);
        return List.copyOf(wrapped);
    }
}
