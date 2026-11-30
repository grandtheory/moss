package io.github.grandtheory.moss.harness;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.port.Clock;

/**
 * 周期性关闭空闲 Runtime；只关进程，不结束 Session。
 *
 * <p>调度线程是 daemon；{@link #tick()} 单独暴露给测试，不依赖真实等待。
 */
public final class IdleRuntimeReaper implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(IdleRuntimeReaper.class);

    private final SessionKernelRegistry registry;
    private final Duration idleTimeout;
    private final Duration interval;
    private final Clock clock;
    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closed = new AtomicBoolean();
    private volatile ScheduledExecutorService executor;

    public IdleRuntimeReaper(SessionKernelRegistry registry, Duration idleTimeout,
                             Duration interval, Clock clock) {
        if (registry == null) {
            throw new IllegalArgumentException("registry 不能为空");
        }
        if (idleTimeout == null || idleTimeout.isNegative()) {
            throw new IllegalArgumentException("idleTimeout 不能为负数");
        }
        if (interval == null || interval.isZero() || interval.isNegative()) {
            throw new IllegalArgumentException("interval 必须大于 0");
        }
        if (clock == null) {
            throw new IllegalArgumentException("clock 不能为空");
        }
        this.registry = registry;
        this.idleTimeout = idleTimeout;
        this.interval = interval;
        this.clock = clock;
    }

    /** 启动回收；idleTimeout=0 时禁用，重复调用幂等。 */
    public void start() {
        if (idleTimeout.isZero()) {
            log.info("idle reaper disabled");
            return;
        }
        if (closed.get() || !started.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService scheduled = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "moss-idle-reaper");
            thread.setDaemon(true);
            return thread;
        });
        executor = scheduled;
        // close 可能在本线程创建 executor 之前跑完；这里补一次检查，避免留下无人关闭的调度器。
        if (closed.get()) {
            scheduled.shutdownNow();
            return;
        }
        long millis = interval.toMillis();
        try {
            scheduled.scheduleWithFixedDelay(this::safeTick, millis, millis, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException rejected) {
            // close() 可能在上面那次 closed 检查之后关掉 executor。
            scheduled.shutdownNow();
            return;
        }
        log.info("idle reaper started idleTimeout={}ms interval={}ms",
                idleTimeout.toMillis(), millis);
    }

    int tick() {
        if (closed.get() || idleTimeout.isZero()) {
            return 0;
        }
        int reaped = registry.reapIdle(clock.now().minus(idleTimeout));
        if (reaped > 0) {
            log.info("idle reaper closed {} runtime(s)", reaped);
        }
        return reaped;
    }

    private void safeTick() {
        try {
            tick();
        } catch (RuntimeException failure) {
            log.warn("idle reaper tick failed: {}", failure.getMessage());
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        ScheduledExecutorService scheduled = executor;
        if (scheduled != null) {
            scheduled.shutdownNow();
        }
        if (started.get()) {
            log.info("idle reaper stopped");
        }
    }
}
