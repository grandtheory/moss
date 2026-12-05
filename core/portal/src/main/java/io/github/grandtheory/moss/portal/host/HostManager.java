package io.github.grandtheory.moss.portal.host;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketSession;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/**
 * 一个 Principal 一个 Host；懒启动、复用、空闲回收、登出不停。
 *
 * <p>M1 只有一个 allowed Principal；map 已按 principalId 建，M2 不需要改接口。
 */
public final class HostManager {

    private static final Logger log = LoggerFactory.getLogger(HostManager.class);

    private final HostLauncher launcher;
    private final MossPortalProperties properties;
    private final PortalAuditService audit;
    private final Map<String, PrincipalHost> hosts = new ConcurrentHashMap<>();
    private final ScheduledExecutorService reaper;
    private final Semaphore startSlots;

    public HostManager(
            HostLauncher launcher,
            MossPortalProperties properties,
            PortalAuditService audit) {
        this.launcher = launcher;
        this.properties = properties;
        this.audit = audit;
        this.startSlots = new Semaphore(properties.host().maxStarting());
        this.reaper = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "moss-host-reaper");
            thread.setDaemon(true);
            return thread;
        });
        long interval = Math.max(1000, properties.host().reapInterval().toMillis());
        reaper.scheduleWithFixedDelay(this::reapIdle, interval, interval, TimeUnit.MILLISECONDS);
    }

    /** 触发启动（异步）；同一 Principal 并发调用只起一个 Host。 */
    public HostStatus ensureStarted(
            PrincipalContext identity, RuntimeLocation location) {
        String principalId = identity.principal().principalId();
        PrincipalHost audited = null;
        String auditReason = null;
        HostStatus status;
        synchronized (this) {
            PrincipalHost existing = hosts.get(principalId);
            boolean active = existing != null && existing.state != HostState.FAILED;
            PrincipalHost host;
            if (!active && activeOrStarting() >= properties.host().maxActive()) {
                host = hosts.computeIfAbsent(principalId, PrincipalHost::new);
                if (host.markCapacity()) {
                    audited = host;
                    auditReason = "capacity";
                }
            } else {
                host = hosts.computeIfAbsent(principalId, PrincipalHost::new);
                if (host.ensureStarted(identity, location)) {
                    audited = host;
                    auditReason = "busy";
                }
            }
            status = host.status();
        }
        // 审计可能走 JDBC；放在锁外，避免 DB 抖动时阻塞其他 Principal 的进入请求。
        if (audited != null) {
            audited.recordStartFailed(auditReason);
        }
        return status;
    }

    private long activeOrStarting() {
        return hosts.values().stream()
                .filter(host -> host.state != HostState.FAILED)
                .count();
    }

    public HostStatus status(String principalId) {
        PrincipalHost host = hosts.get(principalId);
        return host == null ? HostStatus.of(HostState.NEW) : host.status();
    }

    /** 代理前取 ready Host；NEW/STARTING/FAILED 都拒绝。 */
    public ProxyTarget requireReady(String principalId) {
        PrincipalHost host = hosts.get(principalId);
        if (host == null) {
            throw new HostNotReadyException(HostStatus.of(HostState.NEW));
        }
        HostRuntime runtime = host.readyRuntime();
        if (runtime == null) {
            throw new HostNotReadyException(host.status());
        }
        host.touch();
        return runtime;
    }

    public void touch(String principalId) {
        PrincipalHost host = hosts.get(principalId);
        if (host != null) {
            host.touch();
        }
    }

    public void registerSocket(String principalId, WebSocketSession session) {
        PrincipalHost host = hosts.get(principalId);
        if (host != null) {
            host.sockets.add(session);
            host.touch();
        }
    }

    public void unregisterSocket(String principalId, WebSocketSession session) {
        PrincipalHost host = hosts.get(principalId);
        if (host != null) {
            host.sockets.remove(session);
        }
    }

    /** 管理面/测试用；M1 只由空闲回收和 shutdown 调用。 */
    public void stop(String principalId, String reason) {
        PrincipalHost host = hosts.get(principalId);
        if (host == null) {
            return;
        }
        // 先置 STOPPING 并停进程，再移出 map；窗口内 ensureStarted 不会起第二个 Host。
        host.stop(reason, PortalEventType.HOST_STOPPED);
        hosts.remove(principalId, host);
    }

    private void reapIdle() {
        long now = System.currentTimeMillis();
        Duration idle = properties.host().idle();
        for (Map.Entry<String, PrincipalHost> entry : hosts.entrySet()) {
            PrincipalHost host = entry.getValue();
            try {
                if (host.beginIdleReap(now, idle)) {
                    host.cleanup("idle", PortalEventType.HOST_IDLE_REAPED);
                    hosts.remove(entry.getKey(), host);
                }
            } catch (RuntimeException failure) {
                // 一次回收失败不能让整个 reaper 线程退出。
                log.error("moss host reap failed principal={}", entry.getKey(), failure);
            }
        }
    }

    private void record(String principalId, PortalEventType type, String detail) {
        try {
            audit.record(
                    properties.tenantId(), principalId, "grandtheory",
                    null, type, detail);
        } catch (RuntimeException failure) {
            log.error("portal audit failed type={} principal={}", type, principalId, failure);
        }
    }

    @PreDestroy
    public void close() {
        reaper.shutdownNow();
        List.copyOf(hosts.keySet()).forEach(principalId -> stop(principalId, "shutdown"));
    }

    private final class PrincipalHost {

        private final String principalId;
        private final CopyOnWriteArraySet<WebSocketSession> sockets = new CopyOnWriteArraySet<>();
        private final AtomicLong lastUsed = new AtomicLong();
        private volatile HostState state = HostState.NEW;
        private volatile String reason;
        private volatile HostRuntime runtime;
        private volatile Thread starter;

        private PrincipalHost(String principalId) {
            this.principalId = principalId;
        }

        /** @return true 表示因启动槽位已满而拒绝，调用方需在锁外写审计。 */
        private synchronized boolean ensureStarted(PrincipalContext identity, RuntimeLocation location) {
            if (state == HostState.READY
                    || state == HostState.STARTING
                    || state == HostState.STOPPING) {
                return false;
            }
            if (!startSlots.tryAcquire()) {
                state = HostState.FAILED;
                reason = "busy";
                return true;
            }
            state = HostState.STARTING;
            reason = null;
            Thread thread = Thread.ofVirtual().name("moss-host-start-" + principalId).start(() -> {
                HostRuntime started = null;
                boolean failed = false;
                try {
                    started = launcher.launch(
                            identity, location,
                            properties.toolGuard().enabled());
                    synchronized (PrincipalHost.this) {
                        if (state != HostState.STARTING) {
                            // 启动途中被 stop/close：不能把 READY 写回去。
                            runtime = null;
                            launcher.stop(started);
                            return;
                        }
                        runtime = started;
                        lastUsed.set(System.currentTimeMillis());
                        state = HostState.READY;
                    }
                    // 先记 HOST_STARTED，再挂 onExit；进程若已退出，thenRun 立即执行，
                    // 审计顺序仍是 started → stopped。
                    record(principalId, PortalEventType.HOST_STARTED, "ready");
                    try {
                        watchExit(started);
                    } catch (RuntimeException ignored) {
                        // 没有 process handle 时不影响已就绪的 Host。
                    }
                } catch (RuntimeException | Error failure) {
                    if (started != null) {
                        try {
                            launcher.stop(started);
                        } catch (RuntimeException stopFailure) {
                            log.warn("moss portal host cleanup failed principal={}",
                                    principalId, stopFailure);
                        }
                    }
                    synchronized (PrincipalHost.this) {
                        if (state == HostState.STARTING) {
                            runtime = null;
                            state = HostState.FAILED;
                            reason = "start_failed";
                            failed = true;
                        }
                    }
                    if (failed) {
                        log.warn("moss portal host start failed principal={}",
                                principalId, failure);
                        record(principalId, PortalEventType.HOST_START_FAILED, "start_failed");
                    }
                } finally {
                    startSlots.release();
                }
            });
            starter = thread;
            return false;
        }

        private void watchExit(HostRuntime started) {
            var host = started.host();
            if (host == null || host.process() == null) {
                return;
            }
            host.process().onExit().thenRun(() -> exited(started));
        }

        private void exited(HostRuntime exited) {
            synchronized (this) {
                if (runtime != exited) {
                    return;
                }
                runtime = null;
                state = HostState.FAILED;
                reason = "exited";
            }
            closeSockets();
            try {
                launcher.stop(exited);
            } catch (RuntimeException failure) {
                log.warn("moss portal host cleanup after exit failed principal={}",
                        principalId, failure);
            }
            record(principalId, PortalEventType.HOST_STOPPED, "exited");
        }

        private HostStatus status() {
            return new HostStatus(state, reason);
        }

        private HostRuntime readyRuntime() {
            return state == HostState.READY ? runtime : null;
        }

        private void touch() {
            if (state == HostState.READY) {
                lastUsed.set(System.currentTimeMillis());
            }
        }

        private synchronized boolean beginIdleReap(long now, Duration idle) {
            if (state != HostState.READY
                    || now - lastUsed.get() < idle.toMillis()) {
                return false;
            }
            state = HostState.STOPPING;
            return true;
        }

        /** 容量拒绝也要落状态，否则 /portal/starting 轮询永远看到 NEW；审计由调用方在锁外写。 */
        private synchronized boolean markCapacity() {
            if (state == HostState.READY
                    || state == HostState.STARTING
                    || state == HostState.STOPPING) {
                return false;
            }
            state = HostState.FAILED;
            reason = "capacity";
            return true;
        }

        private void recordStartFailed(String why) {
            record(principalId, PortalEventType.HOST_START_FAILED, why);
        }

        private void stop(String why, PortalEventType type) {
            Thread inFlight;
            synchronized (this) {
                if (state == HostState.STOPPING) {
                    return;
                }
                state = HostState.STOPPING;
                inFlight = starter;
            }
            if (inFlight != null) {
                inFlight.interrupt();
            }
            cleanup(why, type);
            if (inFlight != null && inFlight != Thread.currentThread()) {
                try {
                    inFlight.join(5_000);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }

        private void cleanup(String why, PortalEventType type) {
            closeSockets();
            HostRuntime closing;
            synchronized (this) {
                closing = runtime;
                runtime = null;
            }
            if (closing != null) {
                try {
                    launcher.stop(closing);
                } catch (RuntimeException failure) {
                    log.warn("moss portal host stop failed principal={}", principalId, failure);
                }
            }
            record(principalId, type, why);
        }

        private void closeSockets() {
            sockets.forEach(session -> {
                try {
                    session.close(CloseStatus.GOING_AWAY);
                } catch (Exception ignored) {
                    // 连接可能已经关闭。
                }
            });
        }
    }
}
