package io.github.grandtheory.moss.harness;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.TurnGateway;
import io.github.grandtheory.moss.application.port.TurnResult;

/**
 * 常驻宿主：组合根暴露给渠道/CLI 的入口 + 进程生命周期。
 *
 * <p>{@link #submit} 记账在途 turn；{@link #close(Duration)} 先停止接受新 turn，
 * 在宽限期内等在途完成，再关闭全部 Runtime。宿主不持有数据库，数据库由
 * {@link MossAssembly} 在本类关闭后释放。
 */
public final class MossServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MossServer.class);

    private final TenancyService tenancy;
    private final TurnGateway gateway;
    private final SessionKernelRegistry registry;
    private final IdleRuntimeReaper reaper;
    private final BooleanSupplier storesHealthy;
    private final Duration shutdownGrace;
    private final ToolGuardHttpServer toolGuard;

    private final AtomicBoolean started = new AtomicBoolean();
    private final AtomicBoolean closing = new AtomicBoolean();
    private final Object flightMonitor = new Object();
    private int inFlightTurns;

    MossServer(TenancyService tenancy, TurnGateway gateway, SessionKernelRegistry registry,
               IdleRuntimeReaper reaper, BooleanSupplier storesHealthy, Duration shutdownGrace) {
        this(tenancy, gateway, registry, reaper, storesHealthy, shutdownGrace, null);
    }

    MossServer(TenancyService tenancy, TurnGateway gateway, SessionKernelRegistry registry,
               IdleRuntimeReaper reaper, BooleanSupplier storesHealthy, Duration shutdownGrace,
               ToolGuardHttpServer toolGuard) {
        this.tenancy = tenancy;
        this.gateway = gateway;
        this.registry = registry;
        this.reaper = reaper;
        this.storesHealthy = storesHealthy;
        this.shutdownGrace = shutdownGrace;
        this.toolGuard = toolGuard;
    }

    /** 测试用：guard 未启用时为 null。 */
    ToolGuardHttpServer toolGuard() {
        return toolGuard;
    }

    /** 启动 idle 回收；一次性 CLI 不调用。重复调用幂等。 */
    public void start() {
        if (closing.get()) {
            throw new IllegalStateException("MossServer is closing");
        }
        if (started.compareAndSet(false, true)) {
            try {
                if (toolGuard != null) {
                    toolGuard.start();
                }
                reaper.start();
            } catch (RuntimeException | java.io.IOException failure) {
                if (toolGuard != null) {
                    toolGuard.close();
                }
                started.set(false);
                throw new IllegalStateException("启动 MossServer 失败", failure);
            }
            log.info("moss server started");
        }
    }

    /** 渠道解析一次身份后可复用同一个 context。 */
    public TenancyContext enter(String tenantId, String provider,
                                String externalId, String displayName) {
        requireOpen();
        return tenancy.enter(tenantId, provider, externalId, displayName);
    }

    /** 已解析 context 的一轮；在途计数覆盖整个调用。 */
    public TurnResult submit(TenancyContext context, String text) {
        enterFlight();
        try {
            return gateway.submit(context, text);
        } finally {
            exitFlight();
        }
    }

    /** 便捷入口：身份进入 + 一轮。 */
    public TurnResult submit(String tenantId, String provider,
                             String externalId, String displayName, String text) {
        enterFlight();
        try {
            return gateway.submit(tenantId, provider, externalId, displayName, text);
        } finally {
            exitFlight();
        }
    }

    /** 关闭 Runtime，不结束 Session。 */
    public void stop(TenancyContext context) {
        requireOpen();
        gateway.stop(context);
    }

    /** 结束 Session 并关闭 Runtime。 */
    public void endSession(TenancyContext context) {
        requireOpen();
        gateway.endSession(context);
    }

    public Health health() {
        boolean storesOk;
        try {
            storesOk = storesHealthy.getAsBoolean();
        } catch (RuntimeException failure) {
            log.warn("store health check failed: {}", failure.getMessage());
            storesOk = false;
        }
        int turns;
        synchronized (flightMonitor) {
            turns = inFlightTurns;
        }
        return new Health(storesOk, registry.activeRuntimes(), turns, closing.get());
    }

    /**
     * 优雅停机：停止接受新 turn，等在途完成，再关闭全部 Runtime。
     *
     * <p>grace 用完后强制关闭；在途 turn 由 Runtime 关闭路径收口为 FAILED。
     */
    public void close(Duration grace) {
        if (grace == null || grace.isNegative()) {
            throw new IllegalArgumentException("grace 不能为负数");
        }
        if (!closing.compareAndSet(false, true)) {
            return;
        }
        int inFlight;
        synchronized (flightMonitor) {
            inFlight = inFlightTurns;
        }
        log.info("server closing inFlight={} grace={}ms", inFlight, grace.toMillis());
        long deadline = System.nanoTime() + grace.toNanos();
        reaper.close();
        boolean drained = awaitInFlight(deadline);
        // 在途 turn 的工具调用还要用 guard；等 drain 完再停端点。
        if (toolGuard != null) {
            toolGuard.close();
        }
        long remainingNanos = Math.max(0, deadline - System.nanoTime());
        registry.close(Duration.ofNanos(remainingNanos));
        log.info("server closed drained={} remaining={} shutdownGraceLeft={}ms",
                drained, registry.activeRuntimes(),
                TimeUnit.NANOSECONDS.toMillis(remainingNanos));
    }

    @Override
    public void close() {
        close(shutdownGrace);
    }

    private void requireOpen() {
        if (closing.get()) {
            throw new IllegalStateException("MossServer is closing");
        }
    }

    private void enterFlight() {
        synchronized (flightMonitor) {
            if (closing.get()) {
                throw new IllegalStateException("MossServer is closing");
            }
            inFlightTurns++;
        }
    }

    private void exitFlight() {
        synchronized (flightMonitor) {
            inFlightTurns--;
            if (inFlightTurns == 0) {
                flightMonitor.notifyAll();
            }
        }
    }

    private boolean awaitInFlight(long deadline) {
        synchronized (flightMonitor) {
            while (inFlightTurns > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(flightMonitor, remaining);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            }
            return true;
        }
    }

    /** 健康快照；不包含路径、密钥或会话内容。 */
    public record Health(boolean storesOk, int runtimes, int inFlightTurns, boolean closing) {
    }
}
