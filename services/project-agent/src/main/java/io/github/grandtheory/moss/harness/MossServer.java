package io.github.grandtheory.moss.harness;

import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.TurnGateway;
import io.github.grandtheory.moss.application.port.TurnEvent;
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

    /** 重新校验固定身份归属链仍激活（停用 Principal/Workspace/Agent/Tenant 后拒绝）。 */
    public PrincipalContext requireLiveIdentity(PrincipalContext identity) {
        requireOpen();
        return tenancy.requireLiveIdentity(identity);
    }

    /** 启动 Host 前解析固定身份；不创建 Session。 */
    public PrincipalContext resolve(String tenantId, String provider,
                                    String externalId, String displayName) {
        requireOpen();
        return tenancy.resolve(tenantId, provider, externalId, displayName);
    }

    /** 采纳 DSH 创建的 session id 到 Moss ledger。 */
    public io.github.grandtheory.moss.domain.Session adoptSession(
            PrincipalContext identity, String sessionId) {
        requireOpen();
        return tenancy.adoptSession(identity, sessionId);
    }

    /** 会话的项目归属；分支门禁读这条唯一事实。 */
    public io.github.grandtheory.moss.application.SessionProject sourceProject(
            PrincipalContext identity, String sessionId) {
        requireOpen();
        return tenancy.sourceProject(identity, sessionId);
    }

    /** 把 DSH 新建的分支会话挂到源会话所在项目。 */
    public io.github.grandtheory.moss.domain.Session linkBranch(
            PrincipalContext identity, String sourceSessionId, String childSessionId) {
        requireOpen();
        return tenancy.linkBranch(identity, sourceSessionId, childSessionId);
    }

    /** 校验会话属于固定身份且仍可续跑。 */
    public io.github.grandtheory.moss.domain.Session requireAdoptedSession(
            PrincipalContext identity, String sessionId) {
        requireOpen();
        return tenancy.requireAdoptedSession(identity, sessionId);
    }

    /** DSH 释放会话（Host 回收/停机/重启）：置为休眠可续，不是真正结束。 */
    public java.util.Optional<io.github.grandtheory.moss.domain.Session> disposeAdoptedSession(
            io.github.grandtheory.moss.application.PrincipalContext identity, String sessionId) {
        requireOpen();
        return tenancy.disposeAdoptedSession(identity, sessionId);
    }

    /** 显式结束会话；只用于真正终态。 */
    public void endAdoptedSession(
            io.github.grandtheory.moss.application.PrincipalContext identity, String sessionId) {
        requireOpen();
        tenancy.endAdoptedSession(identity, sessionId);
    }

    /** 该 session 是否属于固定身份；用于拒绝审计。 */
    public boolean ownsSession(
            io.github.grandtheory.moss.application.PrincipalContext identity, String sessionId) {
        requireOpen();
        return tenancy.ownsSession(identity, sessionId);
    }

    /** 属于固定身份的 session 状态；用于区分拒绝 reason。 */
    public java.util.Optional<io.github.grandtheory.moss.domain.SessionStatus> ownedSessionStatus(
            io.github.grandtheory.moss.application.PrincipalContext identity, String sessionId) {
        requireOpen();
        return tenancy.ownedSessionStatus(identity, sessionId);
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

    /** 同 {@link #submit(TenancyContext, String)}，并把本轮事件交给渠道。 */
    public TurnResult submit(TenancyContext context, String text,
                             java.util.function.Consumer<TurnEvent> events) {
        enterFlight();
        try {
            return gateway.submit(context, text, events);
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

    /** 按 sessionId 定向提交一轮；{@code onAccepted} 在 DSH 内核受理 prompt 后回调。 */
    public TurnResult submitSession(String tenantId, String principalId, String sessionId,
                                    String text, java.util.function.Consumer<TurnEvent> events,
                                    Runnable onAccepted) {
        return submitSession(tenantId, principalId, sessionId, text, events, onAccepted, null);
    }

    public TurnResult submitSession(String tenantId, String principalId, String sessionId,
                                    String text, java.util.function.Consumer<TurnEvent> events,
                                    Runnable onAccepted,
                                    java.util.function.BooleanSupplier cancelled) {
        enterFlight();
        try {
            return gateway.submitSession(
                    tenantId, principalId, sessionId, text, events, onAccepted, cancelled);
        } finally {
            exitFlight();
        }
    }

    /** 关闭 Runtime，不结束 Session。 */
    public void stop(TenancyContext context) {
        requireOpen();
        gateway.stop(context);
    }

    /** 按 sessionId 停止 Runtime；不结束 Session，也不要求调用方持有该会话的 context。 */
    public boolean stopSession(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) {
            return false;
        }
        try {
            return registry.stop(sessionId);
        } catch (RuntimeException failure) {
            log.warn("stop session failed session={}: {}", sessionId, failure.getMessage());
            return false;
        }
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
