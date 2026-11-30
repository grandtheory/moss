package io.github.grandtheory.moss.harness;

import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 长驻宿主外壳：装配 {@link MossServer}，安装停机钩子，周期性输出 health。
 *
 * <p>不监听端口，也不提供控制通道；渠道单元后续嵌入 {@link MossServer}。
 */
public final class MossServe {

    private static final Logger log = LoggerFactory.getLogger(MossServe.class);

    private MossServe() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args, System.getenv());
        } catch (RuntimeException failure) {
            System.err.println("moss: " + failure.getMessage());
            Throwable cause = failure.getCause();
            while (cause != null) {
                System.err.println("caused by: " + cause.getClass().getSimpleName()
                        + ": " + cause.getMessage());
                cause = cause.getCause();
            }
            code = 1;
        }
        if (code != 0) {
            System.exit(code);
        }
    }

    static int run(String[] args, Map<String, String> environment) {
        MossConfig config = MossConfig.parse(args, environment);
        MossAssembly assembly = MossAssembly.open(config);
        CountDownLatch stopped = new CountDownLatch(1);
        ScheduledExecutorService health = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "moss-health");
            thread.setDaemon(true);
            return thread;
        });
        Thread hook = new Thread(() -> {
            // 先停 health，再关连接池；避免 tick 对着已关闭的池探测。
            health.shutdownNow();
            // logback 自己的 shutdown hook 可能先停掉日志上下文；这两行走 System.err 保证可见。
            System.err.println("moss: shutdown requested");
            try {
                assembly.close();
            } catch (RuntimeException failure) {
                log.error("shutdown failed: {}", failure.getMessage(), failure);
            } finally {
                System.err.println("moss: shutdown complete");
                stopped.countDown();
            }
        }, "moss-shutdown");
        Runtime.getRuntime().addShutdownHook(hook);

        try {
            assembly.server().start();
            log.info("moss serve started tenant={} storageRoot={} idleTimeout={}ms shutdownGrace={}ms",
                    config.tenantId(), config.storageRoot(),
                    config.idleTimeout().toMillis(), config.shutdownGrace().toMillis());
            long interval = config.healthInterval().toMillis();
            health.scheduleWithFixedDelay(
                    () -> logHealth(assembly.server()), interval, interval, TimeUnit.MILLISECONDS);
            stopped.await();
            return 0;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            assembly.close();
            return 1;
        } catch (RuntimeException failure) {
            assembly.close();
            throw failure;
        } finally {
            health.shutdownNow();
        }
    }

    static void logHealth(MossServer server) {
        MossServer.Health health = server.health();
        log.info("health stores={} runtimes={} turns={} closing={}",
                health.storesOk() ? "ok" : "failed",
                health.runtimes(), health.inFlightTurns(), health.closing());
    }
}
