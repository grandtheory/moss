package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;

/**
 * 读子进程 stderr 是阻塞的 native I/O：pump 若跑在虚拟线程上会 pin 住 carrier；
 * JDK 只临时补 spare carrier，spare 空闲约 30s 退休后不再补偿。这里守住它必须
 * 是平台线程。
 */
class DshRuntimeStderrPumpTest {

    @Test
    void stderrPumpRunsOnDaemonPlatformThread() throws Exception {
        Process process = new ProcessBuilder("sleep", "30").start();
        Thread pump;
        try {
            pump = DshRuntime.startStderrPump(process, line -> {
            });

            assertThat(pump.isVirtual()).isFalse();
            assertThat(pump.isDaemon()).isTrue();
            assertThat(pump.getName()).isEqualTo("dsh-stderr-" + process.pid());
        } finally {
            process.destroyForcibly();
            process.waitFor(5, TimeUnit.SECONDS);
        }

        pump.join(TimeUnit.SECONDS.toMillis(5));
        assertThat(pump.isAlive()).isFalse();
    }
}
