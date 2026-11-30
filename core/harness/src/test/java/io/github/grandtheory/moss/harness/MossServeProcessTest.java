package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** T5 进程级：SIGTERM 走 shutdown hook，退出码按信号约定，日志显示 Runtime/DB 收尾。 */
class MossServeProcessTest {

    @TempDir
    Path tempDir;

    @Test
    void sigtermStopsServeCleanly() throws Exception {
        Path logConfig = Path.of("target/classes/logback.xml").toAbsolutePath();
        assertThat(logConfig).exists();
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(),
                "-Dlogback.configurationFile=" + logConfig,
                "-cp", System.getProperty("java.class.path"),
                MossServe.class.getName(),
                "--storage-root", storage.toString(),
                "--file-isolation", "off",
                "--idle-timeout", "0",
                "--reap-interval", "1s",
                "--shutdown-grace", "1s",
                "--health-interval", "1s");
        Process process = new ProcessBuilder(command)
                .redirectErrorStream(true)
                .start();
        List<String> output = Collections.synchronizedList(new ArrayList<>());
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch healthLogged = new CountDownLatch(1);
        Thread reader = Thread.ofVirtual().start(() -> {
            try (BufferedReader lines = new BufferedReader(
                    new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = lines.readLine()) != null) {
                    output.add(line);
                    if (line.contains("moss serve started")) {
                        started.countDown();
                    }
                    if (line.contains("health stores=")) {
                        healthLogged.countDown();
                    }
                }
            } catch (IOException ignored) {
                // 进程退出时流会断
            }
        });
        try {
            assertThat(started.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(healthLogged.await(10, TimeUnit.SECONDS)).isTrue();
            // 用 kill 而不是 Process.destroy()：后者在 macOS 上会立刻关闭管道，
            // 把 shutdown hook 写到 stderr 的收尾日志丢掉。
            Process signal = new ProcessBuilder(
                    "kill", "-TERM", Long.toString(process.pid())).start();
            assertThat(signal.waitFor(5, TimeUnit.SECONDS)).isTrue();
            assertThat(signal.exitValue()).isZero();

            assertThat(process.waitFor(10, TimeUnit.SECONDS)).isTrue();
            reader.join(5_000);

            assertThat(process.exitValue()).isIn(0, 143);
            assertThat(output).anySatisfy(line -> assertThat(line).contains("moss: shutdown requested"));
            assertThat(output).anySatisfy(line -> assertThat(line).contains("moss: shutdown complete"));
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }
}
