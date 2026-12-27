package io.github.grandtheory.moss.portal.localagent;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import cn.grandtheory.lattice.sdk.model.AgentEvent;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/**
 * Portal SSE 代理：浏览器只连 Portal；Portal 用 caller token 连 Lattice，按当前
 * Principal 的 Main Agent 边在订阅时与生命周期内复检，并把事件归一化为安全字段。
 */
public final class LocalAgentSseService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(LocalAgentSseService.class);
    private static final Pattern STREAM_ID =
            Pattern.compile("session:[A-Za-z0-9_.@-]{1,128}");

    private final LocalAgentProperties properties;
    private final LocalAgentAuthorizer authorizer;
    private final LocalAgentCaller caller;
    private final LocalAgentAudit audit;
    private final LocalAgentEventNormalizer normalizer = new LocalAgentEventNormalizer();
    private final ExecutorService streamExecutor = Executors.newVirtualThreadPerTaskExecutor();
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "moss-local-agent-sse");
                thread.setDaemon(true);
                return thread;
            });
    private final Set<StreamSession> active = ConcurrentHashMap.newKeySet();

    public LocalAgentSseService(LocalAgentProperties properties,
                                LocalAgentAuthorizer authorizer,
                                LocalAgentCaller caller,
                                LocalAgentAudit audit) {
        this.properties = properties;
        this.authorizer = authorizer;
        this.caller = caller;
        this.audit = audit;
    }

    public static String validateStreamId(String streamId) {
        if (streamId == null || !STREAM_ID.matcher(streamId).matches()) {
            throw LocalAgentException.validation("streamId 不合法");
        }
        return streamId;
    }

    public SseEmitter open(String tenantId, String principalId, String agentId,
                           String streamId, long sinceSeq, HttpServletResponse response) {
        validateStreamId(streamId);
        if (sinceSeq < 0) {
            throw LocalAgentException.validation("sinceSeq 不合法");
        }
        authorizer.requireOnlineTarget(tenantId, principalId, agentId);
        audit.streamSubscribed(tenantId, principalId, LocalAgentAudit.safe(agentId), streamId);
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-cache, no-transform");
        response.setHeader("X-Accel-Buffering", "no");

        SseEmitter emitter = new SseEmitter(properties.stream().timeout().toMillis());
        try {
            // 初始注释用于及时 flush 响应头，避免空闲会话的 EventSource 等到首个心跳才 onopen。
            emitter.send(SseEmitter.event().comment("connected"));
        } catch (IOException | RuntimeException failure) {
            throw LocalAgentException.unavailable("事件流暂不可用");
        }
        StreamSession session = new StreamSession(tenantId, principalId, agentId, emitter);
        active.add(session);
        emitter.onCompletion(session::cleanup);
        emitter.onTimeout(session::cleanup);
        emitter.onError(error -> session.cleanup());
        try {
            streamExecutor.execute(() -> run(session, streamId, sinceSeq));
        } catch (RejectedExecutionException shuttingDown) {
            session.cleanup();
            active.remove(session);
            throw LocalAgentException.unavailable("事件流暂不可用");
        }
        return emitter;
    }

    private void run(StreamSession session, String streamId, long sinceSeq) {
        LocalAgentStream upstream = null;
        try {
            upstream = caller.streamEvents(session.agentId, streamId, sinceSeq,
                    event -> session.sendEvent(event));
            session.attach(upstream);
            if (session.isClosed()) {
                upstream.close();
                return;
            }
            session.scheduleHeartbeat(properties.stream().heartbeatInterval());
            session.scheduleRevalidate(properties.stream().revalidateInterval());
            boolean terminated = upstream.awaitTermination(properties.stream().timeout());
            if (session.isClosed()) {
                return;
            }
            if (!terminated) {
                session.finishWithError(
                        LocalAgentErrorCode.UNAVAILABLE.wire(), true);
                return;
            }
            LocalAgentErrorCode mapped = mapUpstreamError(upstream.errorCode());
            session.finishWithError(mapped.wire(), mapped.retryable());
        } catch (LocalAgentException failure) {
            if (!session.isClosed()) {
                session.finishWithError(failure.code().wire(), failure.isRetryable());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!session.isClosed()) {
                session.finishWithError(LocalAgentErrorCode.UNAVAILABLE.wire(), true);
            }
        } catch (RuntimeException failure) {
            log.warn("local agent sse proxy failed: {}", failure.getClass().getSimpleName());
            if (!session.isClosed()) {
                session.finishWithError(LocalAgentErrorCode.UNAVAILABLE.wire(), true);
            }
        } finally {
            if (session.isClosed()) {
                session.cleanup();
            }
            active.remove(session);
        }
    }

    static LocalAgentErrorCode mapUpstreamError(String code) {
        if (code == null || code.isBlank()) {
            return LocalAgentErrorCode.UNAVAILABLE;
        }
        return switch (code.trim()) {
            case "E_NOT_FOUND", "E_HTTP_404" -> LocalAgentErrorCode.NOT_FOUND;
            case "E_FORBIDDEN", "E_UNAUTHORIZED", "E_HTTP_401", "E_HTTP_403" ->
                    LocalAgentErrorCode.FORBIDDEN;
            case "E_VALIDATION" -> LocalAgentErrorCode.VALIDATION;
            default -> LocalAgentErrorCode.UNAVAILABLE;
        };
    }

    @Override
    public void close() {
        for (StreamSession session : Set.copyOf(active)) {
            session.finishWithError(LocalAgentErrorCode.UNAVAILABLE.wire(), true);
        }
        active.clear();
        scheduler.shutdownNow();
        streamExecutor.shutdownNow();
    }

    private final class StreamSession {

        private final String tenantId;
        private final String principalId;
        private final String agentId;
        private final SseEmitter emitter;
        private final Object sendLock = new Object();
        private final AtomicBoolean closed = new AtomicBoolean();
        private final AtomicReference<LocalAgentStream> upstream = new AtomicReference<>();
        private final AtomicReference<ScheduledFuture<?>> heartbeat = new AtomicReference<>();
        private final AtomicReference<ScheduledFuture<?>> revalidate = new AtomicReference<>();
        private final AtomicBoolean revalidating = new AtomicBoolean();
        private final AtomicBoolean heartbeating = new AtomicBoolean();

        private StreamSession(String tenantId, String principalId, String agentId,
                              SseEmitter emitter) {
            this.tenantId = tenantId;
            this.principalId = principalId;
            this.agentId = agentId;
            this.emitter = emitter;
        }

        private boolean isClosed() {
            return closed.get();
        }

        private void attach(LocalAgentStream stream) {
            LocalAgentStream previous = upstream.getAndSet(stream);
            if (previous != null && previous != stream) {
                previous.close();
            }
            if (closed.get()) {
                closeUpstream();
            }
        }

        private void sendEvent(AgentEvent event) {
            if (closed.get()) {
                return;
            }
            try {
                LocalAgentEventNormalizer.NormalizedEvent normalized = normalizer.normalize(event);
                send(SseEmitter.event()
                        .id(String.valueOf(normalized.sequence()))
                        .name("event")
                        .data(normalized, MediaType.APPLICATION_JSON));
            } catch (RuntimeException failed) {
                cleanupAndComplete();
            }
        }

        private void scheduleHeartbeat(Duration interval) {
            long millis = Math.max(100, interval.toMillis());
            ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
                if (closed.get() || !heartbeating.compareAndSet(false, true)) {
                    return;
                }
                try {
                    // 写出同样投递到虚拟线程，避免慢客户端阻塞全局心跳/复检调度线程。
                    streamExecutor.execute(() -> {
                        try {
                            if (!closed.get()) {
                                send(SseEmitter.event().comment("keepalive"));
                            }
                        } catch (RuntimeException failed) {
                            cleanupAndComplete();
                        } finally {
                            heartbeating.set(false);
                        }
                    });
                } catch (RejectedExecutionException shuttingDown) {
                    heartbeating.set(false);
                    finishWithError(LocalAgentErrorCode.UNAVAILABLE.wire(), true);
                }
            }, millis, millis, TimeUnit.MILLISECONDS);
            heartbeat.set(future);
            if (closed.get()) {
                future.cancel(true);
            }
        }

        private void scheduleRevalidate(Duration interval) {
            long millis = Math.max(100, interval.toMillis());
            ScheduledFuture<?> future = scheduler.scheduleAtFixedRate(() -> {
                if (closed.get() || !revalidating.compareAndSet(false, true)) {
                    return;
                }
                try {
                    // 复检会阻塞在 Lattice HTTP 上，放到虚拟线程执行，避免拖住心跳调度线程。
                    streamExecutor.execute(() -> {
                        try {
                            revalidateOnce();
                        } finally {
                            revalidating.set(false);
                        }
                    });
                } catch (RejectedExecutionException shuttingDown) {
                    revalidating.set(false);
                    finishWithError(LocalAgentErrorCode.UNAVAILABLE.wire(), true);
                }
            }, millis, millis, TimeUnit.MILLISECONDS);
            revalidate.set(future);
            if (closed.get()) {
                future.cancel(true);
            }
        }

        private void revalidateOnce() {
            if (closed.get()) {
                return;
            }
            LocalAgentAuthorizer.LifecycleOutcome outcome;
            try {
                outcome = authorizer.lifecycleCheck(tenantId, principalId, agentId);
            } catch (RuntimeException failed) {
                finishWithError(LocalAgentErrorCode.UNAVAILABLE.wire(), true);
                return;
            }
            switch (outcome) {
                case AVAILABLE -> {
                    // still visible and online
                }
                case FORBIDDEN -> finishWithError(
                        LocalAgentErrorCode.FORBIDDEN.wire(), false);
                case OFFLINE -> finishWithError(
                        LocalAgentErrorCode.OFFLINE.wire(), true);
                case UNAVAILABLE -> finishWithError(
                        LocalAgentErrorCode.UNAVAILABLE.wire(), true);
            }
        }

        private void send(SseEmitter.SseEventBuilder event) {
            synchronized (sendLock) {
                try {
                    emitter.send(event);
                } catch (IOException | RuntimeException failure) {
                    throw new RuntimeException(failure);
                }
            }
        }

        private void finishWithError(String code, boolean retryable) {
            if (!closed.get()) {
                try {
                    Map<String, Object> payload = Map.of("code", code, "retryable", retryable);
                    send(SseEmitter.event()
                            .name("portal-error")
                            .data(payload, MediaType.APPLICATION_JSON));
                } catch (RuntimeException ignored) {
                    // client already gone
                }
            }
            cleanup();
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // container already closed
            }
        }

        private void cleanupAndComplete() {
            cleanup();
            try {
                emitter.complete();
            } catch (RuntimeException ignored) {
                // container already closed
            }
        }

        private void cleanup() {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            cancel(heartbeat.getAndSet(null));
            cancel(revalidate.getAndSet(null));
            closeUpstream();
            active.remove(this);
        }

        private void closeUpstream() {
            LocalAgentStream stream = upstream.getAndSet(null);
            if (stream != null) {
                try {
                    stream.close();
                } catch (RuntimeException ignored) {
                    // best effort
                }
            }
        }

        private static void cancel(ScheduledFuture<?> future) {
            if (future != null) {
                future.cancel(true);
            }
        }
    }
}
