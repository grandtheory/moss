package io.github.grandtheory.moss.projectagent.events;

import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.grandtheory.lattice.sdk.LatticeProtocol;
import cn.grandtheory.lattice.sdk.node.EventReplayHandler;
import cn.grandtheory.lattice.sdk.node.EventReplaySink;
import cn.grandtheory.lattice.sdk.node.StreamEvent;
import cn.grandtheory.lattice.sdk.node.SubscribeRequest;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;

/**
 * 会话事件发布器：以事件存储为唯一顺序来源，实时与订阅回放统一经
 * {@link LatticeNode#publish(StreamEvent)} 交给 Lattice SDK（由 SDK 管理 pending、
 * 严格 event_ack 与断线重连补发）。
 */
public final class EventPublisher implements EventReplayHandler {

    public static final String STREAM_PREFIX = "session:";
    private static final int REPLAY_BATCH = 200;
    private static final int MAX_WIRE_CONNECTION_ID_LENGTH = 256;
    private static final int MAX_FRAME_BYTES = LatticeProtocol.MAX_FRAME_BYTES;
    private static final Logger log = LoggerFactory.getLogger(EventPublisher.class);

    /** 出站事件通道；运行时为 node::publish，测试可注入内存记录器。 */
    @FunctionalInterface
    public interface EventSink {
        void publish(StreamEvent event);
    }

    private final WorkbenchEventService events;
    private final EventProjector projector;
    private final java.util.function.Predicate<String> sessionAllowed;
    private volatile EventSink sink;
    private final Map<String, StreamState> streams = new ConcurrentHashMap<>();

    public EventPublisher(WorkbenchEventService events, EventProjector projector) {
        this(events, projector, sessionId -> true);
    }

    public EventPublisher(WorkbenchEventService events, EventProjector projector,
                          java.util.function.Predicate<String> sessionAllowed) {
        this.events = events;
        this.projector = projector;
        this.sessionAllowed = sessionAllowed == null ? sessionId -> true : sessionAllowed;
    }

    public void bind(EventSink sink) {
        this.sink = sink;
        if (sink != null) {
            for (Map.Entry<String, StreamState> entry : streams.entrySet()) {
                requestDrain(entry.getKey(), entry.getValue());
            }
        }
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

    /** Gateway subscribe 帧：从 sinceSeq 之后按存储顺序经 publish 重放，并追平后续实时事件。 */
    @Override
    public void replay(SubscribeRequest request, EventReplaySink replaySink) {
        String streamId = request == null ? null : request.streamId();
        String sessionId = sessionIdOf(streamId);
        if (sessionId == null || !sessionAllowed.test(sessionId)
                || replaySink == null || replaySink.isCancelled()) {
            return;
        }
        StreamState state = streams.get(sessionId);
        if (state == null) {
            long latest = events.latestSeq(sessionId);
            StreamState created = new StreamState(latest, latest > 0);
            StreamState existing = streams.putIfAbsent(sessionId, created);
            state = existing == null ? created : existing;
        }
        state.sendLock.lock();
        try {
            if (replaySink.isCancelled()) {
                return;
            }
            long requested = Math.max(0L, request.sinceSeq());
            long latestNow = events.latestSeq(sessionId);
            long effectiveRequested = Math.min(requested, latestNow);
            long start;
            synchronized (state.lock) {
                if (state.replayPending) {
                    start = effectiveRequested;
                    state.sentSeq = start;
                    state.baselineSeq = Math.min(state.baselineSeq, effectiveRequested);
                    state.replayPending = false;
                } else {
                    start = Math.max(effectiveRequested, state.sentSeq);
                    state.baselineSeq = Math.max(state.baselineSeq, effectiveRequested);
                }
            }
            while (!replaySink.isCancelled()) {
                List<SessionEvent> batch = events.listAfter(sessionId, start, REPLAY_BATCH);
                if (batch.isEmpty()) {
                    break;
                }
                boolean stopped = false;
                for (SessionEvent event : batch) {
                    if (replaySink.isCancelled()) {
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
                            ? sendBounded(wire.get(), sessionId) : SendOutcome.SENT;
                    if (outcome != SendOutcome.FAILED) {
                        synchronized (state.lock) {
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
            if (!replaySink.isCancelled()) {
                synchronized (state.lock) {
                    state.sentSeq = Math.max(state.sentSeq,
                            Math.min(start, events.latestSeq(sessionId)));
                }
            }
        } finally {
            state.sendLock.unlock();
        }
        if (!replaySink.isCancelled()) {
            requestDrain(sessionId, state);
        }
    }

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
        Thread.ofVirtual().name("v46-drain-" + sessionId).start(() -> {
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
            if (sink == null) {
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
                        ? sendBounded(wire.get(), sessionId) : SendOutcome.SENT;
                if (outcome != SendOutcome.FAILED) {
                    synchronized (state.lock) {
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

    private SendOutcome sendBounded(EventProjector.WireEvent wire, String sessionId) {
        try {
            Map<String, Object> frame = new LinkedHashMap<>();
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
            frame.put("connectionId", "\u0001".repeat(MAX_WIRE_CONNECTION_ID_LENGTH));
            frame.put("epoch", Long.MAX_VALUE);
            frame.put("payload", wire.envelope());
            int frameBytes = JsonSupport.toJson(frame).getBytes(StandardCharsets.UTF_8).length;
            if (frameBytes > MAX_FRAME_BYTES) {
                log.warn("skip oversized projected event session={} seq={} type={} bytes={}",
                        sessionId, wire.sequence(), wire.type(), frameBytes);
                return SendOutcome.SKIPPED;
            }
        } catch (RuntimeException invalid) {
            log.warn("skip unserializable projected event session={} seq={}",
                    sessionId, wire.sequence());
            return SendOutcome.SKIPPED;
        }
        EventSink current = sink;
        if (current == null) {
            return SendOutcome.FAILED;
        }
        try {
            StreamEvent event = new StreamEvent(wire.eventId(), wire.streamId(),
                    wire.sequence(), wire.envelope(), wire.commandId(), wire.correlationId());
            current.publish(event);
            return SendOutcome.SENT;
        } catch (RuntimeException rejected) {
            log.warn("event publish rejected session={} seq={} type={}: {}",
                    sessionId, wire.sequence(), wire.type(), rejected.getMessage());
            return SendOutcome.FAILED;
        }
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
        long sentSeq;
        boolean replayPending;
        final Set<String> heldEventIds = new HashSet<>();

        StreamState(long baselineSeq, boolean replayPending) {
            this.baselineSeq = baselineSeq;
            this.sentSeq = baselineSeq;
            this.replayPending = replayPending;
        }
    }
}
