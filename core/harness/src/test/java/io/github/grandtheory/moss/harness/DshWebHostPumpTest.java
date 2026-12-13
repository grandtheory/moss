package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * 读子进程管道是阻塞的 native I/O：pump 若跑在虚拟线程上会 pin 住 carrier；JDK
 * 只临时补 spare carrier，spare 空闲约 30s 退休后不再补偿，常驻 pump 会让整个
 * 门户的请求虚拟线程排队。这里守住生产调用点产出的两个 pump 都必须是平台线程。
 */
class DshWebHostPumpTest {

    @Test
    void startPumpsUsesDaemonPlatformThreads() throws Exception {
        Process process = new ProcessBuilder("sleep", "30").start();
        Thread stdout;
        Thread stderr;
        try {
            Thread[] pumps = DshWebHost.startPumps(
                    process, new AtomicReference<>(), new CountDownLatch(1), "p_test", null);
            stdout = pumps[0];
            stderr = pumps[1];

            assertThat(stdout.isVirtual()).isFalse();
            assertThat(stderr.isVirtual()).isFalse();
            assertThat(stdout.isDaemon()).isTrue();
            assertThat(stderr.isDaemon()).isTrue();
            assertThat(stdout.getName()).isEqualTo("moss-dsh-stdout-p_test");
            assertThat(stderr.getName()).isEqualTo("moss-dsh-stderr-p_test");
        } finally {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }

        // 子进程被杀后管道 EOF，pump 应该自己退出。
        stdout.join(TimeUnit.SECONDS.toMillis(5));
        stderr.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(stdout.isAlive()).isFalse();
        assertThat(stderr.isAlive()).isFalse();
    }
}
