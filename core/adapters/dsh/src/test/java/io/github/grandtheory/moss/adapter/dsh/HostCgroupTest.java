package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class HostCgroupTest {

    @TempDir
    Path temp;

    @Test
    void disabledWhenRootIsNotConfiguredEvenIfLimitsAreSet() {
        HostCgroup cgroup = HostCgroup.fromEnvironment(Map.of());
        HostCgroup rootBlank = HostCgroup.fromEnvironment(Map.of(
                HostCgroup.MEMORY_HIGH_ENV, "3G",
                HostCgroup.MEMORY_MAX_ENV, "4G",
                HostCgroup.MEMORY_SWAP_MAX_ENV, "256M"));

        assertThat(cgroup.enabled()).isFalse();
        assertThat(cgroup.toString()).isEqualTo("disabled");
        assertThat(rootBlank.enabled()).isFalse();
    }

    @Test
    void rejectsMissingOrInvalidLimitsWhenRootIsSet() {
        assertThatThrownBy(() -> HostCgroup.fromEnvironment(Map.of(
                HostCgroup.ROOT_ENV, "/sys/fs/cgroup/system.slice/moss-portal.service")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(HostCgroup.MEMORY_HIGH_ENV);
        assertThatThrownBy(() -> HostCgroup.fromEnvironment(Map.of(
                HostCgroup.ROOT_ENV, "/sys/fs/cgroup/system.slice/moss-portal.service",
                HostCgroup.MEMORY_HIGH_ENV, "3G",
                HostCgroup.MEMORY_MAX_ENV, "4G")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(HostCgroup.MEMORY_SWAP_MAX_ENV);
        assertThatThrownBy(() -> HostCgroup.fromEnvironment(Map.of(
                HostCgroup.ROOT_ENV, "relative/cgroup",
                HostCgroup.MEMORY_HIGH_ENV, "3G",
                HostCgroup.MEMORY_MAX_ENV, "4G",
                HostCgroup.MEMORY_SWAP_MAX_ENV, "256M")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("绝对路径");
        assertThatThrownBy(() -> HostCgroup.fromEnvironment(env(
                "/sys/fs/cgroup/test", "3G", "4x", "256M")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(HostCgroup.MEMORY_MAX_ENV);
        assertThatThrownBy(() -> HostCgroup.fromEnvironment(env(
                "/sys/fs/cgroup/test", "5G", "4G", "256M")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能大于");
        assertThatThrownBy(() -> HostCgroup.fromEnvironment(env(
                "/sys/fs/cgroup/test", "3G", "0", "256M")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("必须大于 0");
    }

    @Test
    void acquiresLeaseUnderUidBudgetWithLimitsAndMemoryController() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));

        Path lease = cgroup.acquire(30003);
        Path host = lease.getParent();

        assertThat(host).isEqualTo(root.resolve("host-30003"));
        assertThat(lease.getFileName().toString()).startsWith("lease-");
        assertThat(cgroup.leaseCount()).isEqualTo(1);
        assertThat(Files.readString(root.resolve("cgroup.subtree_control")).trim())
                .isEqualTo("+memory");
        assertThat(Files.readString(host.resolve("cgroup.subtree_control")).trim())
                .isEqualTo("+memory");
        assertThat(Files.readString(host.resolve("memory.high")))
                .isEqualTo(Long.toString(3L * 1024 * 1024 * 1024));
        assertThat(Files.readString(host.resolve("memory.max")))
                .isEqualTo(Long.toString(4L * 1024 * 1024 * 1024));
        assertThat(Files.readString(host.resolve("memory.swap.max")))
                .isEqualTo(Long.toString(256L * 1024 * 1024));
    }

    @Test
    void acceptsHighEqualToMaxAndWritesBothLimits() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "4G", "4G", "256M"));

        Path lease = cgroup.acquire(30003);
        Path host = lease.getParent();

        assertThat(Files.readString(host.resolve("memory.high")))
                .isEqualTo(Long.toString(4L * 1024 * 1024 * 1024));
        assertThat(Files.readString(host.resolve("memory.max")))
                .isEqualTo(Long.toString(4L * 1024 * 1024 * 1024));
    }

    @Test
    void doesNotAppendMemoryControllerTwice() throws IOException {
        Path root = fakeCgroupRoot();
        Files.writeString(root.resolve("cgroup.subtree_control"), "memory\n");
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));

        cgroup.acquire(30003);

        assertThat(Files.readString(root.resolve("cgroup.subtree_control")).trim())
                .isEqualTo("memory");
    }

    @Test
    void eachProcessGetsItsOwnLeaseAndParentIsRemovedAfterLastRelease() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));

        Path first = cgroup.acquire(30003);
        Path second = cgroup.acquire(30003);
        Path host = first.getParent();
        assertThat(second).isNotEqualTo(first);
        assertThat(second.getParent()).isEqualTo(host);
        assertThat(cgroup.leaseCount()).isEqualTo(2);

        cgroup.release(30003, first);
        assertThat(first).doesNotExist();
        assertThat(second).exists();
        assertThat(host).exists();
        assertThat(cgroup.leaseCount()).isEqualTo(1);

        removeFakeHostFiles(host);
        cgroup.release(30003, second);
        assertThat(second).doesNotExist();
        assertThat(host).doesNotExist();
        assertThat(cgroup.leaseCount()).isZero();
    }

    @Test
    void releaseWithoutAcquireLeavesDirectoryAlone() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));
        Path lease = Files.createDirectory(root.resolve("lease-stray"));

        cgroup.release(30003, lease);

        assertThat(lease).exists();
    }

    @Test
    void killsLeftoverProcessesInReleasedLeaseBeforeCleanup() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));
        Path lease = cgroup.acquire(30003);
        Files.writeString(lease.resolve("cgroup.kill"), "");

        cgroup.release(30003, lease);

        assertThat(Files.readString(lease.resolve("cgroup.kill"))).isEqualTo("1");
        assertThat(cgroup.leaseCount()).isZero();
    }

    @Test
    void concurrentAcquireAndReleaseKeepsLeaseCountConsistent() throws Exception {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));
        int threads = 4;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> futures = new ArrayList<>();
        try {
            for (int t = 0; t < threads; t++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < 10; i++) {
                        Path lease = cgroup.acquire(30003);
                        cgroup.release(30003, lease);
                    }
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(10, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(cgroup.leaseCount()).isZero();
    }

    @Test
    void failsClosedWhenRootDirectoryIsMissing() {
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(
                temp.resolve("missing").toString(), "3G", "4G", "256M"));

        assertThatThrownBy(() -> cgroup.acquire(30003))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("根目录不存在");
    }

    @Test
    void failsClosedWhenSubtreeControlIsMissing() throws IOException {
        Path root = Files.createDirectory(temp.resolve("not-cgroup"));
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));

        assertThatThrownBy(() -> cgroup.acquire(30003))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("cgroup.subtree_control");
    }

    @Test
    void rejectsUidBelowPrincipalRange() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));

        assertThatThrownBy(() -> cgroup.acquire(999))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("30000");
    }

    @Test
    void wrapMovesExecingProcessIntoLeaseBeforeRunningCommand() throws Exception {
        Path procs = temp.resolve("cgroup.procs");
        Files.writeString(procs, "");

        List<String> wrapped = HostCgroup.wrap(procs, List.of("/bin/sh", "-c", "echo started"));
        Process process = new ProcessBuilder(wrapped).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes()).trim();
        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isZero();
        assertThat(output).isEqualTo("started");
        assertThat(Files.readString(procs).trim()).isEqualTo(Long.toString(process.pid()));
    }

    @Test
    void wrapFailsClosedWhenCgroupProcsCannotBeWritten() throws Exception {
        Path marker = temp.resolve("should-not-exist");
        Path missingProcs = temp.resolve("missing/cgroup.procs");

        List<String> wrapped = HostCgroup.wrap(missingProcs,
                List.of("/bin/sh", "-c", "echo ran > \"" + marker + "\""));
        Process process = new ProcessBuilder(wrapped).redirectErrorStream(true).start();
        assertThat(process.waitFor(5, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).isNotZero();
        assertThat(marker).doesNotExist();
    }

    @Test
    void setprivLauncherDoesNotStartCommandWhenCgroupAcquireFails() {
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(
                temp.resolve("missing").toString(), "3G", "4G", "256M"));
        Path marker = temp.resolve("should-not-exist");

        assertThatThrownBy(() -> new SetprivLauncher(cgroup).start(
                List.of("/bin/sh", "-c", "echo ran > \"" + marker + "\""),
                temp, Map.of(), 30003))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("无法建立内存限额");
        assertThat(marker).doesNotExist();
    }

    @Test
    void setprivLauncherReleasesLeaseWhenProcessStartFails() throws IOException {
        Path root = fakeCgroupRoot();
        HostCgroup cgroup = HostCgroup.fromEnvironment(env(root.toString(), "3G", "4G", "256M"));
        Path missingCwd = temp.resolve("missing-cwd");

        assertThatThrownBy(() -> new SetprivLauncher(cgroup).start(
                List.of("/bin/true"), missingCwd, Map.of("PATH", "/usr/bin:/bin"), 30003))
                .isInstanceOf(IOException.class)
                .hasMessageContaining("无法建立文件隔离");
        assertThat(cgroup.leaseCount()).isZero();
    }

    private Path fakeCgroupRoot() throws IOException {
        Path root = Files.createDirectory(temp.resolve("cgroup-root"));
        Files.writeString(root.resolve("cgroup.subtree_control"), "");
        return root;
    }

    private static Map<String, String> env(String root, String high, String max, String swap) {
        return Map.of(
                HostCgroup.ROOT_ENV, root,
                HostCgroup.MEMORY_HIGH_ENV, high,
                HostCgroup.MEMORY_MAX_ENV, max,
                HostCgroup.MEMORY_SWAP_MAX_ENV, swap);
    }

    private static void removeFakeHostFiles(Path host) throws IOException {
        // 真实 cgroupfs 的接口文件不阻止 rmdir；普通临时目录里要先删掉替身文件。
        Files.deleteIfExists(host.resolve("memory.high"));
        Files.deleteIfExists(host.resolve("memory.max"));
        Files.deleteIfExists(host.resolve("memory.swap.max"));
        Files.deleteIfExists(host.resolve("cgroup.subtree_control"));
    }
}
