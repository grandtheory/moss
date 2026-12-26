package io.github.grandtheory.moss.projectagent.events;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.gateway.GatewayClient;
import io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound;

/**
 * 会话事件发布器：每流严格按 sequence 递增发送；event_ack 确认位点；
 * subscribe(sinceSeq) 从持久化事件存储重放；重连后重发未确认事件。
 *
 * <p>实时发送以事件存储为唯一顺序来源：{@link #onEvent} 只触发 drain，
 * drain 从 sentSeq 之后读取持久化事件并按 seq 升序发送，因此并发写入即使发布调用乱序，
 * 也不会跳过更小序号的事件。{@link #prepare} 在首次写入前记录流基线，避免把历史事件当实时事件重发；
 * {@link #hold}/{@link #release} 用于 message.append 在 result 发出前暂缓两个受理事件的可见性。
 */
public final class EventPublisher {

    public static final String STREAM_PREFIX = "session:";
    private static final int REPLAY_BATCH = 200;
    private static final int MAX_WIRE_CONNECTION_ID_LENGTH = 256;
    private static final Logger log = LoggerFactory.getLogger(EventPublisher.class);

    private final WorkbenchEventService events;
    private final EventProjector projector;
    private final java.util.function.Predicate<String> sessionAllowed;
    private volatile GatewayOutbound outbound;
    private final Map<String, StreamState> streams = new ConcurrentHashMap<>();
    private final Map<String, AtomicBoolean> subscriptions = new ConcurrentHashMap<>();

    public EventPublisher(WorkbenchEventService events, EventProjector projector) {
        this(events, projector, sessionId -> true);
    }

    public EventPublisher(WorkbenchEventService events, EventProjector projector,
                          java.util.function.Predicate<String> sessionAllowed) {
        this.events = events;
        this.projector = projector;
        this.sessionAllowed = sessionAllowed == null ? sessionId -> true : sessionAllowed;
    }

    public void bind(GatewayOutbound outbound) {
        this.outbound = outbound;
    }

    public static String streamIdFor(String sessionId) {
        return STREAM_PREFIX + sessionId;
    }

    public static String sessionIdOf(String streamId) {
        if (streamId == null || !streamId.startsWith(STREAM_PREFIX)) {
            return null;
        }
        String id = streamId.substring(STREAM_PREFIX.length());
        return id.isBlank() ? null : id;
    }

    private static boolean publishableSession(String sessionId) {
        return sessionId != null && !sessionId.startsWith("task-")
                && !sessionId.startsWith("principal-");
    }

    /** 在向某 session 写入首个事件前记录基线（已存在状态保持不变）。 */
    public void prepare(String sessionId) {
        if (!publishableSession(sessionId)) {
            return;
        }
        streams.computeIfAbsent(sessionId, id -> {
            long latest = events.latestSeq(id);
            // 已有历史事件时（典型为进程重启后），不自动越过历史发送更高 seq；
            // 先等 Gateway 的 subscribe(sinceSeq) 给出游标再按序补发，避免漏掉未确认旧事件。
            return new StreamState(latest, latest > 0);
        });
    }

    /** 暂缓发布指定事件（事件仍需先 prepare/创建流状态）；用于 result 之前的受理事件。 */
    public void hold(String sessionId, String eventId) {
        if (!publishableSession(sessionId) || eventId == null) {
            return;
        }
        prepare(sessionId);
        StreamState state = streams.get(sessionId);
        synchronized (state.lock) {
            state.heldEventIds.add(eventId);
        }
    }

    /** 释放被 hold 的事件并触发按序发送。 */
    public void release(String sessionId, String eventId) {
        if (!publishableSession(sessionId) || eventId == null) {
            return;
        }
        StreamState state = streams.get(sessionId);
        if (state == null) {
            return;
        }
        synchronized (state.lock) {
            state.heldEventIds.remove(eventId);
        }
        requestDrain(sessionId, state);
    }

    public void onEvent(SessionEvent event) {
        String sessionId = event.sessionId();
        if (!publishableSession(sessionId) || !sessionAllowed.test(sessionId)) {
            return;
        }
        StreamState state = streams.get(sessionId);
        if (state == null) {
            long baseline = 0L;
            boolean replayPending = false;
            try {
                List<SessionEvent> earliest = events.listAfter(sessionId, 0L, 1);
                // 只有该会话确实已有更早历史事件（典型为跨进程重启/外部写入）才等待 subscribe 游标；
                // 新会话（含首条 Attention 事件，绕过 EventRecorder.prepare）的第一条事件应实时发送。
                if (!earliest.isEmpty() && earliest.getFirst().seq() < event.seq()) {
                    baseline = Math.max(0L, event.seq() - 1);
                    replayPending = baseline > 0;
                }
            } catch (RuntimeException failure) {
                baseline = Math.max(0L, event.seq() - 1);
                replayPending = baseline > 0;
            }
            StreamState created = new StreamState(baseline, replayPending);
            StreamState existing = streams.putIfAbsent(sessionId, created);
            state = existing == null ? created : existing;
        }
        boolean mayReleasePending;
        synchronized (state.lock) {
            mayReleasePending = state.replayPending && event.seq() <= state.baselineSeq;
        }
        if (mayReleasePending) {
            // 并发首条事件竞争时，只有确认当前事件就是该会话最早事件，才解除由较高 seq 事件建立的等待回放状态。
            boolean isEarliest = false;
            try {
                List<SessionEvent> earliest = events.listAfter(sessionId, 0L, 1);
                isEarliest = !earliest.isEmpty() && earliest.getFirst().seq() == event.seq();
            } catch (RuntimeException ignored) {
                // 查询失败时保持等待回放，交给后续 subscribe 游标处理。
            }
            if (isEarliest) {
                synchronized (state.lock) {
                    if (state.replayPending && event.seq() <= state.baselineSeq) {
                        state.baselineSeq = Math.min(state.baselineSeq,
                                Math.max(0L, event.seq() - 1));
                        state.sentSeq = Math.min(state.sentSeq, state.baselineSeq);
                        state.replayPending = false;
                    }
                }
            }
        }
        requestDrain(sessionId, state);
    }

    public void onConnected() {
        for (Map.Entry<String, StreamState> entry : streams.entrySet()) {
            StreamState state = entry.getValue();
            state.sendLock.lock();
            try {
                synchronized (state.lock) {
                    if (!state.replayPending) {
                        state.sentSeq = Math.max(state.ackedSeq, state.baselineSeq);
                    }
                }
            } finally {
                state.sendLock.unlock();
            }
            requestDrain(entry.getKey(), state);
        }
    }

    public void onDisconnected() {
        // 保持状态；重连后从 max(ackedSeq, baselineSeq) 补发未确认事件。
    }

    public void onEventAck(String streamId, String eventId, long sequence) {
        String sessionId = sessionIdOf(streamId);
        if (sessionId == null) {
            return;
        }
        StreamState state = streams.get(sessionId);
        if (state == null || sequence <= 0) {
            return;
        }
        Optional<SessionEvent> stored;
        try {
            stored = events.findByEventId(eventId);
        } catch (RuntimeException failure) {
            log.warn("event_ack lookup failed session={} seq={}: {}",
                    sessionId, sequence, failure.getClass().getSimpleName());
            return;
        }
        if (stored.isEmpty() || !sessionId.equals(stored.get().sessionId())
                || stored.get().seq() != sequence) {
            return;
        }
        synchronized (state.lock) {
            // 只接受已经在本连接发送/发送中的确认，避免伪造或超大 ack 推进位点。
            long maxKnown = Math.max(state.sentSeq, state.inFlightSeq);
            if (sequence > maxKnown) {
                return;
            }
            state.ackedSeq = Math.max(state.ackedSeq, sequence);
            if (state.sentSeq < state.ackedSeq) {
                state.sentSeq = state.ackedSeq;
            }
        }
    }

    /** 在异步启动回放线程前先登记订阅取消标记，避免紧随其后的 unsubscribe 丢失。 */
    public void prepareSubscription(String subscriptionId) {
        if (subscriptionId == null || subscriptionId.isBlank()) {
            return;
        }
        subscriptions.computeIfAbsent(subscriptionId, ignored -> new AtomicBoolean(false));
    }

    /** Gateway subscribe 帧：对 streamId 从 >= sinceSeq 且 > 已发送位点 重放。 */
    public void subscribe(String subscriptionId, String streamId, Long sinceSeq) {
        String parsedSessionId = sessionIdOf(streamId);
        String key = subscriptionId == null
                ? (parsedSessionId == null ? null : "sub-" + parsedSessionId)
                : subscriptionId;
        if (key == null) {
            return;
        }
        AtomicBoolean cancelled = subscriptions.computeIfAbsent(key, ignored -> new AtomicBoolean(false));
        try {
            if (cancelled.get() || parsedSessionId == null
                    || !sessionAllowed.test(parsedSessionId)) {
                return;
            }
            String sessionId = parsedSessionId;
            StreamState state = streams.get(sessionId);
            if (state == null) {
                GatewayOutbound outCheck = outbound;
                if (outCheck == null || !outCheck.isEstablished()) {
                    return;
                }
                state = streams.computeIfAbsent(sessionId, id -> {
                    long latest = events.latestSeq(id);
                    return new StreamState(latest, latest > 0);
                });
            }
            state.sendLock.lock();
            try {
                if (cancelled.get()) {
                    return;
                }
                GatewayOutbound out = outbound;
                if (out == null || !out.isEstablished()) {
                    return;
                }
                long requested = sinceSeq == null ? 0L : Math.max(0L, sinceSeq);
                long latestNow = events.latestSeq(sessionId);
                // 调用方游标不能超过存储当前最新 seq；否则 poisoned sentSeq 会吞掉后续实时事件。
                long effectiveRequested = Math.min(requested, latestNow);
                long start;
                synchronized (state.lock) {
                    if (state.replayPending) {
                        // 重启/历史流：遵从 Gateway 的游标重放（可低于 baselineSeq），再切回实时；
                        // 同时降低重发下界，避免重放中途断线后 onConnected 跳过低 seq 事件。
                        start = effectiveRequested;
                        state.sentSeq = start;
                        state.baselineSeq = Math.min(state.baselineSeq, effectiveRequested);
                        state.replayPending = false;
                    } else {
                        start = Math.max(effectiveRequested, state.sentSeq);
                        state.baselineSeq = Math.max(state.baselineSeq, effectiveRequested);
                    }
                }
                while (!cancelled.get()) {
                    List<SessionEvent> batch = events.listAfter(sessionId, start, REPLAY_BATCH);
                    if (batch.isEmpty()) {
                        break;
                    }
                    boolean stopped = false;
                    for (SessionEvent event : batch) {
                        if (cancelled.get()) {
                            return;
                        }
                        boolean skip = false;
                        synchronized (state.lock) {
                            if (event.seq() <= state.sentSeq) {
                                start = event.seq();
                                skip = true;
                            } else if (state.heldEventIds.contains(event.eventId())) {
                                stopped = true;
                                skip = true;
                            } else {
                                state.inFlightSeq = event.seq();
                            }
                        }
                        if (skip) {
                            if (stopped) {
                                break;
                            }
                            continue;
                        }
                        Optional<EventProjector.WireEvent> wire = projectSafely(event);
                        SendOutcome outcome = wire.isPresent()
                                ? sendBounded(out, wire.get(), sessionId) : SendOutcome.SENT;
                        synchronized (state.lock) {
                            state.inFlightSeq = -1;
                            if (outcome != SendOutcome.FAILED) {
                                state.sentSeq = Math.max(state.sentSeq, event.seq());
                                start = event.seq();
                            }
                        }
                        if (outcome == SendOutcome.FAILED) {
                            return;
                        }
                    }
                    if (stopped || batch.size() < REPLAY_BATCH) {
                        break;
                    }
                }
                // 空重放或已追平：把发送位点推进到 min(游标, 当前最新)，防止之后从 0 重放历史。
                if (!cancelled.get()) {
                    synchronized (state.lock) {
                        state.sentSeq = Math.max(state.sentSeq,
                                Math.min(start, events.latestSeq(sessionId)));
                    }
                }
            } finally {
                state.sendLock.unlock();
            }
        } finally {
            subscriptions.remove(key, cancelled);
        }
    }

    public void unsubscribe(String subscriptionId) {
        if (subscriptionId == null) {
            return;
        }
        AtomicBoolean existing = subscriptions.get(subscriptionId);
        if (existing != null) {
            existing.set(true);
        }
    }

    /**
     * 触发实时 drain：锁空闲时同步执行以保持顺序与测试语义；
     * 回放/其它流发送占用 sendLock 时不阻塞调用线程（DSH 读线程、TurnBridge 回调与 Attention 监听器），
     * 改为单 worker 异步合并补发，且不会丢失在 worker 退出边界到达的新事件。
     */
    private void requestDrain(String sessionId, StreamState state) {
        if (state.sendLock.tryLock()) {
            try {
                drainLocked(sessionId, state);
            } finally {
                state.sendLock.unlock();
            }
            return;
        }
        state.drainPending.set(true);
        if (state.drainWorker.compareAndSet(false, true)) {
            startDrainWorker(sessionId, state);
        }
    }

    private void startDrainWorker(String sessionId, StreamState state) {
        Thread.ofVirtual().name("v44-drain-" + sessionId).start(() -> {
            try {
                while (true) {
                    state.drainPending.set(false);
                    state.sendLock.lock();
                    try {
                        drainLocked(sessionId, state);
                    } finally {
                        state.sendLock.unlock();
                    }
                    if (!state.drainPending.get()) {
                        state.drainWorker.set(false);
                        if (!state.drainPending.get()) {
                            return;
                        }
                        if (!state.drainWorker.compareAndSet(false, true)) {
                            return;
                        }
                    }
                }
            } catch (RuntimeException failure) {
                state.drainWorker.set(false);
                log.warn("async event drain failed session={}: {}", sessionId,
                        failure.getClass().getSimpleName());
                if (state.drainPending.get() && state.drainWorker.compareAndSet(false, true)) {
                    startDrainWorker(sessionId, state);
                }
            }
        });
    }

    private void drainLocked(String sessionId, StreamState state) {
        while (true) {
            GatewayOutbound out = outbound;
            if (out == null || !out.isEstablished()) {
                return;
            }
            long cursor;
            synchronized (state.lock) {
                if (state.replayPending) {
                    return;
                }
                cursor = state.sentSeq;
            }
            List<SessionEvent> batch = events.listAfter(sessionId, cursor, REPLAY_BATCH);
            if (batch.isEmpty()) {
                return;
            }
            boolean held = false;
            for (SessionEvent event : batch) {
                boolean skip = false;
                synchronized (state.lock) {
                    if (event.seq() <= state.sentSeq) {
                        skip = true;
                    } else if (state.heldEventIds.contains(event.eventId())) {
                        held = true;
                        skip = true;
                    } else {
                        state.inFlightSeq = event.seq();
                    }
                }
                if (skip) {
                    if (held) {
                        break;
                    }
                    continue;
                }
                Optional<EventProjector.WireEvent> wire = projectSafely(event);
                SendOutcome outcome = wire.isPresent()
                        ? sendBounded(out, wire.get(), sessionId) : SendOutcome.SENT;
                synchronized (state.lock) {
                    state.inFlightSeq = -1;
                    if (outcome != SendOutcome.FAILED) {
                        state.sentSeq = Math.max(state.sentSeq, event.seq());
                    }
                }
                if (outcome == SendOutcome.FAILED) {
                    return;
                }
            }
            if (held || batch.size() < REPLAY_BATCH) {
                return;
            }
        }
    }

    private Optional<EventProjector.WireEvent> projectSafely(SessionEvent event) {
        try {
            return projector.project(event);
        } catch (RuntimeException failure) {
            log.warn("project event failed session={} seq={} type={}: {}",
                    event.sessionId(), event.seq(), event.type(),
                    failure.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static SendOutcome sendBounded(GatewayOutbound out, EventProjector.WireEvent wire,
                                           String sessionId) {
        try {
            // 与 GatewayClient.sendEvent 发送的完整 JSON 帧保持一致；connectionId/epoch 使用协议上限估算，
            // 把 commandId/correlationId 的 JSON 转义膨胀与帧包装字段都计入预算。
            Map<String, Object> frame = new java.util.LinkedHashMap<>();
            frame.put("v", 1);
            frame.put("type", "event");
            frame.put("eventId", wire.eventId());
            frame.put("streamId", wire.streamId());
            frame.put("sequence", wire.sequence());
            if (wire.commandId() != null && !wire.commandId().isBlank()) {
                frame.put("commandId", wire.commandId());
            }
            if (wire.correlationId() != null && !wire.correlationId().isBlank()) {
                frame.put("correlationId", wire.correlationId());
            }
            // 控制字符在 JSON 中按 6 字节转义，可作为任意 256 字符 connectionId 的序列化上界。
            frame.put("connectionId", "\u0001".repeat(MAX_WIRE_CONNECTION_ID_LENGTH));
            frame.put("epoch", Long.MAX_VALUE);
            frame.put("payload", wire.envelope());
            int frameBytes = JsonSupport.toJson(frame).getBytes(StandardCharsets.UTF_8).length;
            if (frameBytes > GatewayClient.MAX_FRAME_BYTES) {
                // 单条投影事件（含帧包装字段）超过帧上限时跳过而不是永久卡住整个流（sequence 仍可继续递增）。
                log.warn("skip oversized projected event session={} seq={} type={} bytes={}",
                        sessionId, wire.sequence(), wire.type(), frameBytes);
                return SendOutcome.SKIPPED;
            }
        } catch (RuntimeException invalid) {
            log.warn("skip unserializable projected event session={} seq={}",
                    sessionId, wire.sequence());
            return SendOutcome.SKIPPED;
        }
        return out.sendEvent(wire.eventId(), wire.streamId(), wire.sequence(),
                wire.commandId(), wire.correlationId(), wire.envelope())
                ? SendOutcome.SENT : SendOutcome.FAILED;
    }

    private enum SendOutcome {
        SENT, FAILED, SKIPPED
    }

    private static final class StreamState {
        final Object lock = new Object();
        final ReentrantLock sendLock = new ReentrantLock();
        final AtomicBoolean drainPending = new AtomicBoolean(false);
        final AtomicBoolean drainWorker = new AtomicBoolean(false);
        long baselineSeq;
        long ackedSeq;
        long sentSeq;
        long inFlightSeq = -1L;
        boolean replayPending;
        final Set<String> heldEventIds = new HashSet<>();

        StreamState(long baselineSeq, boolean replayPending) {
            this.baselineSeq = baselineSeq;
            this.sentSeq = baselineSeq;
            this.replayPending = replayPending;
        }
    }
}
