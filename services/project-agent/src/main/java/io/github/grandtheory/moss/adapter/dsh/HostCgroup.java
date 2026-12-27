package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 每个 Principal 的 Host/session runtime cgroup v2 内存限额。
 *
 * <p>生产门户的 systemd unit 通过 {@code Delegate=yes} + {@code DelegateSubgroup=init.scope}
 * 把 unit 根 cgroup 交给 {@code moss} 用户，主进程（portal）在 {@code init.scope} 里。
 * 门户在 unit 根 cgroup 下为每个 Principal UID 建 {@code host-<uid>} 父 cgroup 并写
 * {@code memory.high}/{@code memory.max}/{@code memory.swap.max}；每个受管进程（Host、
 * 会话 runtime）再占一个 {@code host-<uid>/lease-<uuid>} 子 cgroup，父级限额对
 * 整个子树生效，同一 UID 的进程共享这一份预算。子进程在 exec 前由外层 shell 把自己
 * 写进所属 lease 的 {@code cgroup.procs}；到硬上限时内核只在该 UID 的 cgroup 内
 * 杀最大进程，不会拖死整机或其他 Principal。
 *
 * <p>配置来自四个环境变量：{@code MOSS_HOST_CGROUP_ROOT} 为空/未设置时整个机制关闭
 * （其余三个限额被忽略，本地开发、macOS 与 staging 不受影响）；设置后
 * {@code MOSS_HOST_MEMORY_HIGH}、{@code MOSS_HOST_MEMORY_MAX}、{@code MOSS_HOST_MEMORY_SWAP_MAX}
 * 三个限额都必填，取值为带可选 K/M/G 后缀的正整数（1024 进制），且 HIGH 不能大于 MAX。
 * 配置非法在构造时抛 {@link IllegalArgumentException}（门户启动即失败）；目录/权限/写入
 * 失败在 {@link #acquire(int)} 抛 {@link IOException}，Host 启动 fail-closed，不静默退化。
 *
 * <p>每个受管进程的 {@link #acquire(int)} 创建独立 lease 子 cgroup，{@link #release(int, Path)}
 * 只清理自己的 lease：写 {@code cgroup.kill}（内核 ≥ 5.14；更老内核回退为按
 * {@code cgroup.procs} 发 SIGKILL），等成员退出后尽力删除空目录。同一 UID 的最后一个
 * lease 释放后删除父 {@code host-<uid>}；并发/先后退出不会误删其他进程正在使用的目录。
 */
final class HostCgroup {

    static final String ROOT_ENV = "MOSS_HOST_CGROUP_ROOT";
    static final String MEMORY_HIGH_ENV = "MOSS_HOST_MEMORY_HIGH";
    static final String MEMORY_MAX_ENV = "MOSS_HOST_MEMORY_MAX";
    static final String MEMORY_SWAP_MAX_ENV = "MOSS_HOST_MEMORY_SWAP_MAX";

    private static final Logger log = LoggerFactory.getLogger(HostCgroup.class);
    private static final Pattern SIZE = Pattern.compile("^([0-9]+)([KkMmGg]?)$");
    private static final long KILL_WAIT_MILLIS = 500;
    private static final HostCgroup DISABLED = new HostCgroup(null, 0, 0, 0);

    private final Object lock = new Object();
    private final Map<Integer, Set<Path>> leases = new HashMap<>();
    private final Path root;
    private final long memoryHigh;
    private final long memoryMax;
    private final long memorySwapMax;

    private HostCgroup(Path root, long memoryHigh, long memoryMax, long memorySwapMax) {
        this.root = root;
        this.memoryHigh = memoryHigh;
        this.memoryMax = memoryMax;
        this.memorySwapMax = memorySwapMax;
    }

    static HostCgroup fromEnvironment(Map<String, String> environment) {
        String rootValue = trimmed(environment.get(ROOT_ENV));
        if (rootValue == null) {
            return DISABLED;
        }
        Path root = Path.of(rootValue).normalize();
        if (!root.isAbsolute()) {
            throw new IllegalArgumentException(ROOT_ENV + " 必须是绝对路径: " + rootValue);
        }
        long memoryHigh = parse(required(environment, MEMORY_HIGH_ENV), MEMORY_HIGH_ENV);
        long memoryMax = parse(required(environment, MEMORY_MAX_ENV), MEMORY_MAX_ENV);
        long memorySwapMax = parse(
                required(environment, MEMORY_SWAP_MAX_ENV), MEMORY_SWAP_MAX_ENV);
        if (memoryHigh > memoryMax) {
            throw new IllegalArgumentException(
                    MEMORY_HIGH_ENV + " 不能大于 " + MEMORY_MAX_ENV);
        }
        return new HostCgroup(root, memoryHigh, memoryMax, memorySwapMax);
    }

    boolean enabled() {
        return root != null;
    }

    /**
     * 为一个即将启动的受管进程登记该 UID 的 cgroup：确保委派根与 {@code host-<uid>}
     * 都开启 memory 控制器并写入父级三个限额，再建一个独立 lease 子 cgroup 返回。
     *
     * <p>未启用抛 {@link IllegalStateException}，UID 低于 Principal 区间抛
     * {@link IllegalArgumentException}；目录、权限或写入失败抛 {@link IOException}
     * （fail-closed）。成功领取后必须由调用方在进程退出或启动失败时调用
     * {@link #release(int, Path)}。
     */
    Path acquire(int osUid) throws IOException {
        if (!enabled()) {
            throw new IllegalStateException("Host cgroup 未启用");
        }
        if (osUid < SetprivLauncher.MIN_PRINCIPAL_UID) {
            throw new IllegalArgumentException(
                    "Principal UID 必须 >= " + SetprivLauncher.MIN_PRINCIPAL_UID + ": " + osUid);
        }
        synchronized (lock) {
            if (!Files.isDirectory(root)) {
                throw new IOException("Host cgroup 根目录不存在或不是目录: " + root);
            }
            ensureMemoryController(root, true);
            Path host = root.resolve("host-" + osUid);
            boolean created = false;
            try {
                if (!Files.isDirectory(host)) {
                    Files.createDirectories(host);
                    created = true;
                }
                writeLimit(host, "memory.high", memoryHigh);
                writeLimit(host, "memory.max", memoryMax);
                writeLimit(host, "memory.swap.max", memorySwapMax);
                ensureMemoryController(host, false);
                Path lease = host.resolve("lease-" + UUID.randomUUID());
                Files.createDirectory(lease);
                leases.computeIfAbsent(osUid, ignored -> new HashSet<>()).add(lease);
                return lease;
            } catch (IOException failure) {
                if (created) {
                    try {
                        Files.deleteIfExists(host);
                    } catch (IOException ignored) {
                        // 留下半成品目录比吞掉原始写入错误更无害；下次 acquire 会复用并重写限额。
                    }
                }
                throw failure;
            }
        }
    }

    /**
     * 释放一次 {@link #acquire(int)} 返回的 lease：只清理这个 lease 子 cgroup——先杀
     * 其遗留后代（{@code cgroup.kill}，不支持时按 {@code cgroup.procs} 回退），等成员
     * 退出后尽力删除空目录；该 UID 没有其他 lease 时再尽力删除空的 {@code host-<uid>}。
     * 删除失败只记日志，下次启动复用并重写限额。
     */
    void release(int osUid, Path lease) {
        if (!enabled() || lease == null) {
            return;
        }
        synchronized (lock) {
            Set<Path> active = leases.get(osUid);
            if (active == null || !active.remove(lease)) {
                log.debug("Host cgroup release without acquire uid={} path={}", osUid, lease);
                return;
            }
            cleanupLease(lease);
            if (active.isEmpty()) {
                leases.remove(osUid);
                Path host = lease.getParent();
                if (host != null) {
                    cleanupHost(host);
                }
            }
        }
    }

    /** 测试观测用：当前活跃 lease 数。 */
    int leaseCount() {
        synchronized (lock) {
            return leases.values().stream().mapToInt(Set::size).sum();
        }
    }

    /**
     * 在 setpriv 命令前包一层 shell：先把当前 shell（即将 exec 的同一 PID）写进
     * lease cgroup，写入失败立即退出（fail-closed），成功再 exec 原命令。shell 只做
     * 内建 echo + exec，入组前的内存占用可忽略。
     */
    static List<String> wrap(Path cgroupProcs, List<String> command) {
        List<String> wrapped = new ArrayList<>(command.size() + 4);
        wrapped.add("/bin/sh");
        wrapped.add("-c");
        wrapped.add("echo $$ > \"$0\" || exit 1; exec \"$@\"");
        wrapped.add(cgroupProcs.toString());
        wrapped.addAll(command);
        return List.copyOf(wrapped);
    }

    @Override
    public String toString() {
        return root == null
                ? "disabled"
                : "root=" + root + " high=" + memoryHigh + " max=" + memoryMax
                        + " swapMax=" + memorySwapMax;
    }

    private void cleanupLease(Path lease) {
        killLeftovers(lease);
        awaitEmpty(lease);
        try {
            Files.deleteIfExists(lease);
        } catch (IOException failure) {
            logCleanupFailure(lease, failure);
        }
    }

    private void cleanupHost(Path host) {
        awaitEmpty(host);
        try {
            Files.deleteIfExists(host);
        } catch (IOException failure) {
            logCleanupFailure(host, failure);
        }
    }

    private void killLeftovers(Path cgroupDir) {
        Path procs = cgroupDir.resolve("cgroup.procs");
        Path kill = cgroupDir.resolve("cgroup.kill");
        if (Files.exists(kill)) {
            try {
                Files.writeString(kill, "1");
                return;
            } catch (IOException failure) {
                log.warn("host cgroup kill failed path={}: {}", kill, failure.getMessage());
            }
        }
        String members = readProcs(procs);
        if (members.isEmpty()) {
            return;
        }
        if (!Files.exists(kill)) {
            log.warn("host cgroup has no cgroup.kill (kernel >= 5.14 required); "
                    + "falling back to SIGKILL path={} pids={}",
                    cgroupDir, members.replace('\n', ','));
        }
        for (String token : members.split("\\s+")) {
            try {
                ProcessHandle.of(Long.parseLong(token)).ifPresent(ProcessHandle::destroyForcibly);
            } catch (NumberFormatException ignored) {
                // cgroup.procs 只应有 PID；无法解析的条目跳过。
            }
        }
    }

    private static void awaitEmpty(Path cgroupDir) {
        Path procs = cgroupDir.resolve("cgroup.procs");
        if (!Files.isRegularFile(procs)) {
            return;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(KILL_WAIT_MILLIS);
        while (System.nanoTime() < deadline) {
            try {
                if (Files.readString(procs).trim().isEmpty()) {
                    return;
                }
            } catch (IOException failure) {
                return;
            }
            try {
                Thread.sleep(25);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void logCleanupFailure(Path cgroupDir, IOException failure) {
        String procs = readProcs(cgroupDir.resolve("cgroup.procs"));
        if (!procs.isEmpty()) {
            log.info("host cgroup still has processes path={} pids={}",
                    cgroupDir, procs.replace('\n', ','));
        } else {
            log.warn("host cgroup cleanup failed path={}: {}", cgroupDir, failure.getMessage());
        }
    }

    private static String readProcs(Path procs) {
        try {
            return Files.readString(procs).trim();
        } catch (IOException missing) {
            return "";
        }
    }

    private static void ensureMemoryController(Path cgroupDir, boolean requireFile)
            throws IOException {
        Path subtreeControl = cgroupDir.resolve("cgroup.subtree_control");
        if (!Files.isRegularFile(subtreeControl)) {
            if (requireFile) {
                throw new IOException(
                        "不是 cgroup v2 委派目录（缺少 cgroup.subtree_control）: " + cgroupDir);
            }
        } else {
            String current = Files.readString(subtreeControl).trim();
            if (!current.isEmpty() && List.of(current.split("\\s+")).contains("memory")) {
                return;
            }
        }
        try {
            Files.writeString(subtreeControl, "+memory");
        } catch (IOException failure) {
            throw new IOException("无法开启 memory 控制器: " + subtreeControl, failure);
        }
    }

    private static void writeLimit(Path host, String file, long value) throws IOException {
        Path target = host.resolve(file);
        try {
            Files.writeString(target, Long.toString(value));
        } catch (IOException failure) {
            throw new IOException("无法写入 Host cgroup 限额 " + target, failure);
        }
    }

    private static String required(Map<String, String> environment, String name) {
        String value = trimmed(environment.get(name));
        if (value == null) {
            throw new IllegalArgumentException(ROOT_ENV + " 已设置，但缺少必需的 " + name);
        }
        return value;
    }

    private static String trimmed(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static long parse(String value, String name) {
        Matcher matcher = SIZE.matcher(value);
        if (!matcher.matches()) {
            throw new IllegalArgumentException(
                    name + " 必须是带可选 K/M/G 后缀的字节数: " + value);
        }
        long number;
        try {
            number = Long.parseLong(matcher.group(1));
        } catch (NumberFormatException overflow) {
            throw new IllegalArgumentException(name + " 数值过大: " + value);
        }
        long multiplier = switch (matcher.group(2).toUpperCase(java.util.Locale.ROOT)) {
            case "K" -> 1024L;
            case "M" -> 1024L * 1024L;
            case "G" -> 1024L * 1024L * 1024L;
            default -> 1L;
        };
        long bytes;
        try {
            bytes = Math.multiplyExact(number, multiplier);
        } catch (ArithmeticException overflow) {
            throw new IllegalArgumentException(name + " 数值过大: " + value);
        }
        if (bytes <= 0) {
            throw new IllegalArgumentException(name + " 必须大于 0: " + value);
        }
        return bytes;
    }
}
