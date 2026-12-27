package io.github.grandtheory.moss.projectagent.turns;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.projectagent.api.ApiViews;
import io.github.grandtheory.moss.projectagent.api.CommandContext;
import io.github.grandtheory.moss.projectagent.api.DeterministicIds;
import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.api.OperationOutcome;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;

import tools.jackson.databind.JsonNode;

/**
 * 单会话轮次执行：message.append 受理、事件缓冲/投影、终态与产物扫描、取消。
 *
 * <p>每 session 最多一个在途轮次；事件先持久化，result 发出后再由 {@link #activate}
 * 冲刷。轮次线程使用虚拟线程等待内核终态。
 */
public final class SessionTurnRunner {

    private static final Logger log = LoggerFactory.getLogger(SessionTurnRunner.class);
    private static final int FINAL_TEXT_MAX_BYTES = 32 * 1024;
    private static final int PREVIEW_MAX_CODE_POINTS = 500;
    private static final int ERROR_MAX_CODE_POINTS = 1000;
    private static final int ARTIFACT_MAX = 200;
    private static final long DEFAULT_ACCEPT_TIMEOUT_MS = 15_000L;

    private final TurnExecutor executor;
    private final SessionService sessions;
    private final TaskService tasks;
    private final WorkbenchEventService events;
    private final EventRecorder recorder;
    private final InstanceIdentity identity;
    private final Path workspaceRoot;

    private final Map<String, ActiveTurn> activeTurns = new ConcurrentHashMap<>();
    private final Map<String, PendingAppend> pendingAppends = new ConcurrentHashMap<>();

    private record PendingAppend(String message,
                                 CompletableFuture<Map<String, Object>> future) {
    }

    public SessionTurnRunner(TurnExecutor executor, SessionService sessions,
                             TaskService tasks, WorkbenchEventService events,
                             EventRecorder recorder, InstanceIdentity identity,
                             Path workspaceRoot) {
        this.executor = executor;
        this.sessions = sessions;
        this.tasks = tasks;
        this.events = events;
        this.recorder = recorder;
        this.identity = identity;
        this.workspaceRoot = workspaceRoot;
    }

    public boolean isRunning(String sessionId) {
        ActiveTurn turn = sessionId == null ? null : activeTurns.get(sessionId);
        return turn != null && turn.isAcceptedAndActive();
    }

    public Optional<String> activeTurnId(String sessionId) {
        ActiveTurn turn = sessionId == null ? null : activeTurns.get(sessionId);
        return turn == null || !turn.isAcceptedAndActive()
                ? Optional.empty() : Optional.of(turn.turnId);
    }

    /** 等待所有虚拟线程收口（终态写库/产物扫描）完成；用于优雅关闭。 */
    public boolean awaitIdle(Duration timeout) {
        long deadline = System.nanoTime()
                + (timeout == null ? 0L : Math.max(0L, timeout.toNanos()));
        while (true) {
            if (activeTurns.isEmpty()) {
                return true;
            }
            if (System.nanoTime() >= deadline) {
                return false;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return activeTurns.isEmpty();
            }
        }
    }

    public OperationOutcome append(String sessionId, String message, String requestId,
                                   CommandContext ctx) {
        Session session = sessions.find(sessionId)
                .filter(this::owned)
                .orElseThrow(() -> ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND,
                        "会话不存在: " + sessionId));
        String projectId = session.taskId();
        if (projectId != null) {
            Task task = tasks.find(projectId)
                    .filter(this::ownedTask)
                    .orElseThrow(() -> ErrorCodes.error(ErrorCodes.PROJECT_NOT_FOUND,
                            "项目不存在: " + projectId));
            if (task.archived()) {
                throw ErrorCodes.error(ErrorCodes.PROJECT_ARCHIVED,
                        "项目已归档: " + projectId);
            }
        }
        if (session.status() == SessionStatus.ENDED || !session.resumable()) {
            throw ErrorCodes.error(ErrorCodes.SESSION_ENDED,
                    "会话已结束: " + sessionId);
        }

        String msgEventId = DeterministicIds.messageAppendedEventId(sessionId, requestId);
        Optional<SessionEvent> existing = events.findByEventId(msgEventId);
        if (existing.isPresent()) {
            Map<String, Object> payload = ApiViews.payloadOf(existing.get());
            String existingRequest = string(payload.get("requestId"));
            String existingText = string(payload.get("text"));
            if (!requestId.equals(existingRequest) || !message.equals(existingText)) {
                throw ErrorCodes.error(ErrorCodes.CONFLICT,
                        "同一 requestId 对应不同消息");
            }
            LinkedHashMap<String, Object> replay = new LinkedHashMap<>();
            replay.put("accepted", true);
            replay.put("sessionId", sessionId);
            replay.put("turnId", payload.get("turnId"));
            replay.put("messageId", payload.get("messageId"));
            replay.put("requestId", requestId);
            return new OperationOutcome(replay);
        }

        String pendingKey = sessionId + "\u0000" + requestId;
        CompletableFuture<Map<String, Object>> myFuture = new CompletableFuture<>();
        PendingAppend thisPending = new PendingAppend(message, myFuture);
        PendingAppend inFlight = pendingAppends.putIfAbsent(pendingKey, thisPending);
        if (inFlight != null) {
            if (!message.equals(inFlight.message())) {
                throw ErrorCodes.error(ErrorCodes.CONFLICT, "同一 requestId 对应不同消息");
            }
            return awaitConcurrentAppend(inFlight.future(), ctx);
        }
        try {
            if (activeTurns.containsKey(sessionId)) {
                ActiveTurn active = activeTurns.get(sessionId);
                LinkedHashMap<String, Object> details = new LinkedHashMap<>();
                details.put("sessionId", sessionId);
                if (active != null) {
                    details.put("activeTurnId", active.turnId);
                }
                throw new OperationException(ErrorCodes.SESSION_BUSY,
                        "会话已有在途轮次", true, details);
            }
            String turnId = "turn_" + DeterministicIds
                    .sha256Hex(sessionId + ":" + requestId + ":" + System.nanoTime())
                    .substring(0, 20);
            String messageId = "msg_" + DeterministicIds
                    .sha256Hex(turnId + ":" + sessionId).substring(0, 20);
            ActiveTurn active = new ActiveTurn(session, turnId, messageId, requestId,
                    ctx.commandId(), ctx.correlationId(), pendingKey);
            if (activeTurns.putIfAbsent(sessionId, active) != null) {
                throw ErrorCodes.error(ErrorCodes.SESSION_BUSY, "会话已有在途轮次");
            }
            long waitMs = remainingWaitMillis(ctx.deadlineAt());
            Thread.ofVirtual().name("v44-turn-" + turnId).start(() -> {
                try {
                    TurnResult result = executor.submit(
                            identity.tenantId(), identity.principalId(), sessionId,
                            message, active::onRawEvent, active::markAccepted,
                            active::isAbandoned);
                    active.onFinished(result);
                } catch (RuntimeException failure) {
                    active.onFailure(failure);
                } finally {
                    active.onThreadFinished();
                }
            });
            boolean accepted;
            try {
                accepted = active.awaitAccepted(waitMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                active.abandon();
                stopQuietly(sessionId);
                removeIfTurnDone(sessionId, active);
                pendingAppends.remove(pendingKey, thisPending);
                myFuture.completeExceptionally(ErrorCodes.error(ErrorCodes.UNAVAILABLE,
                        "等待内核受理被中断"));
                throw ErrorCodes.error(ErrorCodes.UNAVAILABLE, "等待内核受理被中断");
            }
            if (!accepted) {
                if (active.preAcceptFailure() != null) {
                    OperationException mapped = mapSubmitFailure(active.preAcceptFailure());
                    pendingAppends.remove(pendingKey, thisPending);
                    myFuture.completeExceptionally(mapped);
                    throw mapped;
                }
                active.abandon();
                stopQuietly(sessionId);
                removeIfTurnDone(sessionId, active);
                pendingAppends.remove(pendingKey, thisPending);
                OperationException timeout = ErrorCodes.error(ErrorCodes.TIMEOUT,
                        "等待内核受理超时");
                myFuture.completeExceptionally(timeout);
                throw timeout;
            }

            Map<String, Object> messagePayload = new LinkedHashMap<>();
            messagePayload.put("messageId", messageId);
            messagePayload.put("requestId", requestId);
            messagePayload.put("turnId", turnId);
            messagePayload.put("text", message);
            Map<String, Object> startedPayload = new LinkedHashMap<>();
            startedPayload.put("turnId", turnId);
            startedPayload.put("requestId", requestId);
            startedPayload.put("messageId", messageId);
            String startedEventId = DeterministicIds.turnStartedEventId(sessionId, turnId);
            try {
                recorder.hold(sessionId, msgEventId);
                recorder.hold(sessionId, startedEventId);
                recorder.appendDeferredBatch(List.of(
                        new EventRecorder.Draft(sessionId, projectId,
                                SessionEventType.MESSAGE_APPENDED, messagePayload,
                                ctx.commandId(), ctx.correlationId(), msgEventId),
                        new EventRecorder.Draft(sessionId, projectId,
                                SessionEventType.TURN_STARTED, startedPayload,
                                ctx.commandId(), ctx.correlationId(), startedEventId)));
            } catch (RuntimeException persistenceFailure) {
                releaseQuietly(sessionId, msgEventId);
                releaseQuietly(sessionId, startedEventId);
                active.abandon();
                stopQuietly(sessionId);
                removeIfTurnDone(sessionId, active);
                pendingAppends.remove(pendingKey, thisPending);
                log.warn("persist accepted turn events failed session={} turn={}: {}",
                        sessionId, turnId, persistenceFailure.getClass().getSimpleName());
                throw ErrorCodes.error(ErrorCodes.UNAVAILABLE, "持久化受理事件失败");
            }

            LinkedHashMap<String, Object> acceptedPayload = new LinkedHashMap<>();
            acceptedPayload.put("accepted", true);
            acceptedPayload.put("sessionId", sessionId);
            acceptedPayload.put("turnId", turnId);
            acceptedPayload.put("messageId", messageId);
            acceptedPayload.put("requestId", requestId);
            myFuture.complete(acceptedPayload);
            Runnable afterResult = () -> {
                try {
                    recorder.release(sessionId, msgEventId);
                } catch (RuntimeException failure) {
                    log.warn("release message event failed session={} turn={}: {}",
                            sessionId, turnId, failure.getClass().getSimpleName());
                } finally {
                    try {
                        recorder.release(sessionId, startedEventId);
                    } catch (RuntimeException failure) {
                        log.warn("release turn started event failed session={} turn={}: {}",
                                sessionId, turnId, failure.getClass().getSimpleName());
                    } finally {
                        active.activate();
                    }
                }
            };
            return OperationOutcome.async(acceptedPayload, afterResult);
        } catch (RuntimeException failure) {
            pendingAppends.remove(pendingKey, thisPending);
            ActiveTurn active = activeTurns.get(sessionId);
            if (active != null && active.requestId().equals(requestId)
                    && !active.accepted() && !active.isAbandoned()) {
                activeTurns.remove(sessionId, active);
            }
            if (!myFuture.isDone()) {
                if (failure instanceof OperationException op) {
                    myFuture.completeExceptionally(op);
                } else {
                    myFuture.completeExceptionally(ErrorCodes.error(ErrorCodes.INTERNAL,
                            "提交失败"));
                }
            }
            throw failure;
        }
    }

    private OperationOutcome awaitConcurrentAppend(
            CompletableFuture<Map<String, Object>> inFlight, CommandContext ctx) {
        long waitMs = remainingWaitMillis(ctx.deadlineAt());
        try {
            Map<String, Object> payload = inFlight.get(waitMs, TimeUnit.MILLISECONDS);
            return new OperationOutcome(new LinkedHashMap<>(payload));
        } catch (TimeoutException timeout) {
            throw ErrorCodes.error(ErrorCodes.TIMEOUT, "等待同 requestId 受理超时");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw ErrorCodes.error(ErrorCodes.UNAVAILABLE, "等待受理被中断");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            if (cause instanceof OperationException op) {
                throw op;
            }
            throw ErrorCodes.error(ErrorCodes.INTERNAL, "提交失败");
        }
    }

    private OperationException mapSubmitFailure(Throwable failure) {
        if (failure instanceof OperationException op) {
            return op;
        }
        Throwable probe = failure;
        for (int depth = 0; probe != null && depth < 4; depth++) {
            String probeMessage = probe.getMessage() == null ? "" : probe.getMessage();
            if (probeMessage.toLowerCase().contains("already in progress")) {
                return ErrorCodes.error(ErrorCodes.SESSION_BUSY, "会话已有在途轮次");
            }
            if (probe instanceof IllegalArgumentException) {
                return ErrorCodes.error(ErrorCodes.VALIDATION,
                        probeMessage.isBlank() ? "参数非法" : sanitizeError(probeMessage));
            }
            if (probeMessage.contains("Session 已结束")) {
                return ErrorCodes.error(ErrorCodes.SESSION_ENDED, "会话已结束");
            }
            if (probe instanceof io.github.grandtheory.moss.domain.TenancyAccessException) {
                if (probeMessage.contains("Session") && probeMessage.contains("已结束")) {
                    return ErrorCodes.error(ErrorCodes.SESSION_ENDED, "会话已结束");
                }
                if (probeMessage.contains("Session")) {
                    return ErrorCodes.error(ErrorCodes.SESSION_NOT_FOUND, "会话不存在");
                }
                return ErrorCodes.error(ErrorCodes.FORBIDDEN, "主体或归属不可用");
            }
            probe = probe.getCause();
        }
        log.warn("submit session turn failed: {}", failure.getClass().getSimpleName());
        return ErrorCodes.error(ErrorCodes.UNAVAILABLE, "启动或提交执行内核失败");
    }

    /** 停止当前在途轮次；同步返回最终取消结论。 */
    public OperationOutcome cancel(String sessionId, String reason) {
        ActiveTurn active = activeTurns.get(sessionId);
        if (active == null) {
            return idleCancel(sessionId);
        }
        String normalizedReason = reason == null || reason.isBlank() ? null : reason;
        long waitDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            synchronized (active.lock) {
                if (activeTurns.get(sessionId) != active) {
                    // 上一取消/终态收口已经移除轮次：按该轮终态返回合并结论，不再触碰当前新轮次。
                    return cancelOutcomeAfterRemoval(sessionId, active);
                }
                if (!active.cancelInProgress) {
                    if (!active.accepted || active.abandoned
                            || active.terminalDone || active.result != null
                            || active.failure != null) {
                        return idleCancel(sessionId);
                    }
                    // 取消处理期间保留 activeTurns 条目，阻止新轮次在 stop 返回前启动后被陈旧 stop 误杀。
                    active.cancelReason = normalizedReason;
                    active.cancelInProgress = true;
                    break;
                }
                // 已有并发 cancel 正在执行 stop/等待终态：等待其收口后复用同一结论，避免重复 stop 与误清 reason。
                long remaining = waitDeadline - System.nanoTime();
                if (remaining <= 0) {
                    throw ErrorCodes.error(ErrorCodes.UNAVAILABLE, "取消正在进行");
                }
                try {
                    TimeUnit.NANOSECONDS.timedWait(active.lock,
                            Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw ErrorCodes.error(ErrorCodes.UNAVAILABLE, "等待取消被中断");
                }
            }
        }
        try {
            boolean stopped;
            try {
                stopped = executor.stop(sessionId);
            } catch (RuntimeException failure) {
                log.warn("stop runtime failed: {}", failure.getClass().getSimpleName());
                stopped = false;
            }
            if (!stopped) {
                if (active.isTerminalReady()) {
                    return idleCancel(sessionId);
                }
                active.clearCancelReason(normalizedReason);
                throw ErrorCodes.error(ErrorCodes.UNAVAILABLE, "停止执行内核失败");
            }
            active.awaitTerminal(2000L);
            TurnResult finished = active.resultSnapshot();
            if (finished != null && finished.status() != TurnResult.Status.STOPPED) {
                return idleCancel(sessionId);
            }
            if (finished == null && active.failureSnapshot() != null) {
                return idleCancel(sessionId);
            }
            LinkedHashMap<String, Object> result = new LinkedHashMap<>();
            result.put("accepted", true);
            result.put("sessionId", sessionId);
            result.put("cancelled", true);
            result.put("activeTurnId", active.turnId);
            return new OperationOutcome(result);
        } finally {
            active.onCancelFinished();
        }
    }

    private static OperationOutcome cancelledOutcome(String sessionId, String turnId) {
        LinkedHashMap<String, Object> result = new LinkedHashMap<>();
        result.put("accepted", true);
        result.put("sessionId", sessionId);
        result.put("cancelled", true);
        result.put("activeTurnId", turnId);
        return new OperationOutcome(result);
    }

    private static OperationOutcome cancelOutcomeAfterRemoval(String sessionId, ActiveTurn active) {
        TurnResult finished = active.resultSnapshot();
        if (finished != null && finished.status() == TurnResult.Status.STOPPED) {
            return cancelledOutcome(sessionId, active.turnId);
        }
        return idleCancel(sessionId);
    }

    private static OperationOutcome idleCancel(String sessionId) {
        LinkedHashMap<String, Object> noTurn = new LinkedHashMap<>();
        noTurn.put("accepted", true);
        noTurn.put("sessionId", sessionId);
        noTurn.put("cancelled", false);
        noTurn.put("activeTurnId", null);
        return new OperationOutcome(noTurn);
    }

    private boolean owned(Session session) {
        return session.scope().equals(new SessionScope(
                identity.tenantId(), identity.principalId(),
                identity.workspaceId(), identity.agentId()))
                && identity.tenantId().equals(session.scope().tenantId())
                && identity.principalId().equals(session.scope().principalId());
    }

    private boolean ownedTask(Task task) {
        return identity.tenantId().equals(task.tenantId())
                && identity.principalId().equals(task.principalId())
                && identity.workspaceId().equals(task.workspaceId());
    }

    private void removeIfTurnDone(String sessionId, ActiveTurn active) {
        if (active.isTurnDone()) {
            activeTurns.remove(sessionId, active);
        }
    }

    private void stopQuietly(String sessionId) {
        try {
            executor.stop(sessionId);
        } catch (RuntimeException failure) {
            log.warn("stop runtime failed: {}", failure.getClass().getSimpleName());
        }
    }

    private void releaseQuietly(String sessionId, String eventId) {
        try {
            recorder.release(sessionId, eventId);
        } catch (RuntimeException failure) {
            log.warn("release event failed session={} eventId={}: {}",
                    sessionId, eventId, failure.getClass().getSimpleName());
        }
    }

    private static long remainingWaitMillis(Instant deadlineAt) {
        if (deadlineAt == null) {
            return DEFAULT_ACCEPT_TIMEOUT_MS;
        }
        long millis = deadlineAt.toEpochMilli() - System.currentTimeMillis();
        if (millis <= 0) {
            return 0L;
        }
        return Math.min(millis, DEFAULT_ACCEPT_TIMEOUT_MS);
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private final class ActiveTurn {
        final Session session;
        final String turnId;
        final String messageId;
        final String requestId;
        final String commandId;
        final String correlationId;
        final String pendingKey;
        final Object lock = new Object();
        final Object drainLock = new Object();
        final List<TurnEvent> rawEvents = new ArrayList<>();

        boolean accepted;
        boolean activated;
        boolean terminalWritten;
        boolean terminalDone;
        boolean turnDone;
        boolean cancelInProgress;
        volatile boolean abandoned;
        RuntimeException preAcceptFailure;
        Throwable failure;
        TurnResult result;
        String cancelReason;

        ActiveTurn(Session session, String turnId, String messageId, String requestId,
                   String commandId, String correlationId, String pendingKey) {
            this.session = session;
            this.turnId = turnId;
            this.messageId = messageId;
            this.requestId = requestId;
            this.commandId = commandId;
            this.correlationId = correlationId;
            this.pendingKey = pendingKey;
        }

        String requestId() {
            return requestId;
        }

        boolean accepted() {
            synchronized (lock) {
                return accepted;
            }
        }

        boolean isAcceptedAndActive() {
            synchronized (lock) {
                return accepted && !abandoned;
            }
        }

        boolean isAbandoned() {
            synchronized (lock) {
                return abandoned;
            }
        }

        void onThreadFinished() {
            boolean remove;
            synchronized (lock) {
                turnDone = true;
                lock.notifyAll();
                remove = (!accepted || abandoned) && !cancelInProgress;
            }
            if (remove) {
                activeTurns.remove(session.sessionId(), this);
            }
        }

        void onCancelFinished() {
            synchronized (lock) {
                cancelInProgress = false;
                if (terminalDone || abandoned) {
                    activeTurns.remove(session.sessionId(), this);
                }
                lock.notifyAll();
            }
        }

        void clearCancelReason(String expected) {
            synchronized (lock) {
                if (java.util.Objects.equals(cancelReason, expected)) {
                    cancelReason = null;
                }
            }
        }

        boolean isTurnDone() {
            synchronized (lock) {
                return turnDone;
            }
        }

        boolean isTerminalReady() {
            synchronized (lock) {
                return result != null || failure != null;
            }
        }

        boolean isActivated() {
            synchronized (lock) {
                return activated && !abandoned;
            }
        }

        TurnResult resultSnapshot() {
            synchronized (lock) {
                return result;
            }
        }

        Throwable failureSnapshot() {
            synchronized (lock) {
                return failure;
            }
        }

        void awaitTerminal(long waitMillis) {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            synchronized (lock) {
                while (!terminalDone && !abandoned) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return;
                    }
                    long nanos = Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(50));
                    try {
                        TimeUnit.NANOSECONDS.timedWait(lock, Math.max(nanos, 1_000_000L));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }

        RuntimeException preAcceptFailure() {
            synchronized (lock) {
                return preAcceptFailure;
            }
        }

        void markAccepted() {
            boolean stopNow = false;
            synchronized (lock) {
                if (abandoned) {
                    stopNow = true;
                } else {
                    accepted = true;
                }
                lock.notifyAll();
            }
            if (stopNow && activeTurns.get(session.sessionId()) == this) {
                stopQuietly(session.sessionId());
            }
        }

        boolean awaitAccepted(long waitMillis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMillis);
            synchronized (lock) {
                while (!accepted && preAcceptFailure == null) {
                    long remaining = deadline - System.nanoTime();
                    if (remaining <= 0) {
                        return false;
                    }
                    long nanos = Math.min(remaining, TimeUnit.MILLISECONDS.toNanos(100));
                    TimeUnit.NANOSECONDS.timedWait(lock, Math.max(nanos, 1_000_000L));
                }
                return accepted;
            }
        }

        void abandon() {
            synchronized (lock) {
                abandoned = true;
                rawEvents.clear();
                lock.notifyAll();
            }
        }

        void setCancelReason(String reason) {
            synchronized (lock) {
                this.cancelReason = reason;
            }
        }

        void onRawEvent(TurnEvent event) {
            synchronized (lock) {
                if (abandoned || terminalWritten) {
                    return;
                }
                rawEvents.add(event);
            }
            drain();
        }

        void onFinished(TurnResult finished) {
            synchronized (lock) {
                if (abandoned || result != null || failure != null) {
                    return;
                }
                result = finished;
            }
            drain();
        }

        void onFailure(Throwable thrown) {
            boolean wasAccepted;
            synchronized (lock) {
                if (abandoned) {
                    return;
                }
                wasAccepted = accepted;
                if (wasAccepted) {
                    if (result == null && failure == null) {
                        failure = thrown;
                    }
                } else if (preAcceptFailure == null) {
                    preAcceptFailure = thrown instanceof RuntimeException runtime
                            ? runtime : new IllegalStateException(thrown.getMessage(), thrown);
                }
                lock.notifyAll();
            }
            if (wasAccepted) {
                drain();
            }
        }

        void activate() {
            synchronized (lock) {
                if (abandoned) {
                    return;
                }
                activated = true;
            }
            drain();
        }

        void drain() {
            synchronized (drainLock) {
                synchronized (lock) {
                    if (!activated || abandoned) {
                        return;
                    }
                }
                while (true) {
                    List<TurnEvent> batch;
                    synchronized (lock) {
                        if (abandoned || terminalWritten) {
                            return;
                        }
                        if (rawEvents.isEmpty()) {
                            break;
                        }
                        batch = new ArrayList<>(rawEvents);
                        rawEvents.clear();
                    }
                    for (TurnEvent raw : batch) {
                        synchronized (lock) {
                            if (abandoned || terminalWritten) {
                                return;
                            }
                        }
                        try {
                            projectRawEvent(raw);
                        } catch (RuntimeException failure) {
                            log.warn("project turn event failed session={} turn={}: {}",
                                    session.sessionId(), turnId, failure.getClass().getSimpleName());
                        }
                    }
                }
                TurnResult finished;
                Throwable thrown;
                String reason;
                synchronized (lock) {
                    if (abandoned || terminalWritten) {
                        return;
                    }
                    if (result == null && failure == null) {
                        return;
                    }
                    terminalWritten = true;
                    finished = result;
                    thrown = failure;
                    reason = cancelReason;
                }
                boolean endedWritten = false;
                for (int attempt = 1; attempt <= 3 && !endedWritten; attempt++) {
                    try {
                        writeTurnEnded(this, finished, thrown, reason);
                        endedWritten = true;
                    } catch (RuntimeException failure) {
                        log.warn("write turn ended failed session={} turn={} attempt={}: {}",
                                session.sessionId(), turnId, attempt,
                                failure.getClass().getSimpleName());
                        if (attempt < 3) {
                            try {
                                Thread.sleep(50L);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                break;
                            }
                        }
                    }
                }
                if (!endedWritten) {
                    synchronized (lock) {
                        terminalWritten = false;
                    }
                }
                try {
                    scanArtifacts(this);
                } catch (RuntimeException failure) {
                    log.warn("artifact scan wrapper failed session={} turn={}: {}",
                            session.sessionId(), turnId, failure.getClass().getSimpleName());
                } finally {
                    boolean remove;
                    synchronized (lock) {
                        terminalDone = true;
                        lock.notifyAll();
                        remove = !cancelInProgress;
                    }
                    if (remove) {
                        activeTurns.remove(session.sessionId(), this);
                    }
                    pendingAppends.remove(pendingKey);
                }
            }
        }

        private void projectRawEvent(TurnEvent raw) {
            String type = raw.type();
            if (!"tool/call".equals(type) && !"tool/result".equals(type)) {
                return;
            }
            JsonNode root;
            try {
                root = JsonSupport.parse(raw.json());
            } catch (RuntimeException invalid) {
                return;
            }
            if (root == null || !root.isObject()) {
                return;
            }
            JsonNode data = root.path("data");
            String callId = textOrNull(data.get("callId"));
            if (callId == null) {
                callId = textOrNull(data.get("id"));
            }
            String toolName = textOrNull(data.get("name"));
            if (toolName == null) {
                toolName = textOrNull(data.get("toolName"));
            }
            if ("tool/call".equals(type)) {
                LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
                payload.put("turnId", turnId);
                payload.put("callId", callId);
                payload.put("toolName", toolName);
                recorder.append(session.sessionId(), session.taskId(),
                        SessionEventType.TOOL_CALLED, payload,
                        commandId, correlationId);
                return;
            }
            JsonNode errorNode = data.get("error");
            boolean isError = data.path("isError").asBoolean(false)
                    || (errorNode != null && !errorNode.isNull() && !errorNode.isMissingNode());
            String rawStatus = textOrNull(data.get("status"));
            if (rawStatus == null) {
                rawStatus = textOrNull(data.get("outcome"));
            }
            String status;
            if (isError || "error".equalsIgnoreCase(rawStatus)
                    || "failed".equalsIgnoreCase(rawStatus)
                    || "failure".equalsIgnoreCase(rawStatus)) {
                status = "ERROR";
            } else if (rawStatus == null || "completed".equalsIgnoreCase(rawStatus)
                    || "success".equalsIgnoreCase(rawStatus)
                    || "ok".equalsIgnoreCase(rawStatus)) {
                status = "COMPLETED";
            } else {
                status = "UNKNOWN";
            }
            String preview = preview(extractPreview(data), PREVIEW_MAX_CODE_POINTS);
            LinkedHashMap<String, Object> payload = new LinkedHashMap<>();
            payload.put("turnId", turnId);
            payload.put("callId", callId);
            payload.put("toolName", toolName);
            payload.put("status", status);
            payload.put("preview", preview);
            recorder.append(session.sessionId(), session.taskId(),
                    SessionEventType.TOOL_RESULT, payload,
                    commandId, correlationId);
        }
    }

    private void writeTurnEnded(ActiveTurn active, TurnResult finished, Throwable thrown,
                                String cancelReason) {
        String status;
        String finalText = "";
        boolean truncated = false;
        String error = null;
        long inputTokens = 0;
        long outputTokens = 0;
        if (finished != null) {
            status = finished.status().name();
            finalText = finished.finalText() == null ? "" : finished.finalText();
            byte[] utf8 = finalText.getBytes(StandardCharsets.UTF_8);
            if (utf8.length > FINAL_TEXT_MAX_BYTES) {
                finalText = truncateUtf8(finalText, FINAL_TEXT_MAX_BYTES);
                truncated = true;
            }
            error = finished.error() == null || finished.error().isBlank()
                    ? null : sanitizeError(finished.error());
            if ("STOPPED".equals(status) && cancelReason != null) {
                error = cancelReason;
            }
            inputTokens = finished.usage().inputTokens();
            outputTokens = finished.usage().outputTokens();
        } else {
            status = "FAILED";
            error = thrown == null ? "轮次执行异常"
                    : sanitizeError(thrown.getMessage());
        }
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("inputTokens", inputTokens);
        usage.put("outputTokens", outputTokens);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("turnId", active.turnId);
        payload.put("requestId", active.requestId);
        payload.put("messageId", active.messageId);
        payload.put("status", status);
        payload.put("finalText", finalText);
        payload.put("finalTextTruncated", truncated);
        payload.put("error", error);
        payload.put("usage", usage);
        recorder.append(active.session.sessionId(), active.session.taskId(),
                SessionEventType.TURN_ENDED, payload, active.commandId, active.correlationId,
                DeterministicIds.turnEndedEventId(active.session.sessionId(), active.turnId));
    }

    private String sanitizeError(String message) {
        if (message == null || message.isBlank()) {
            return "轮次执行异常";
        }
        String root = workspaceRoot == null ? null : workspaceRoot.toAbsolutePath().toString();
        String home = System.getProperty("user.home");
        String sanitized = io.github.grandtheory.moss.projectagent.api.PathSanitizer.sanitize(
                message, root, home);
        if (sanitized == null) {
            sanitized = message;
        }
        if (sanitized.codePointCount(0, sanitized.length()) > ERROR_MAX_CODE_POINTS) {
            return sanitized.substring(0,
                    sanitized.offsetByCodePoints(0, ERROR_MAX_CODE_POINTS));
        }
        return sanitized;
    }

    private static String preview(String text, int maxCodePoints) {
        if (text == null) {
            return null;
        }
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        return text.substring(0, text.offsetByCodePoints(0, maxCodePoints));
    }

    private static String truncateUtf8(String text, int maxBytes) {
        int bytes = 0;
        int index = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            int size = new String(Character.toChars(codePoint))
                    .getBytes(StandardCharsets.UTF_8).length;
            if (bytes + size > maxBytes) {
                break;
            }
            bytes += size;
            index += Character.charCount(codePoint);
        }
        return text.substring(0, index);
    }

    private static String extractPreview(JsonNode data) {
        String direct = textOrNull(data.get("text"));
        if (direct != null) {
            return direct;
        }
        direct = textOrNull(data.get("output"));
        if (direct != null) {
            return direct;
        }
        JsonNode content = data.path("message").path("content");
        if (content.isArray()) {
            StringBuilder text = new StringBuilder();
            for (JsonNode block : content) {
                if ("text".equals(block.path("type").asText())) {
                    text.append(block.path("text").asText(""));
                }
            }
            if (!text.isEmpty()) {
                return text.toString();
            }
        }
        return null;
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        String value = node.asText();
        return value == null || value.isBlank() ? null : value;
    }

    private void scanArtifacts(ActiveTurn active) {
        String taskId = active.session.taskId();
        if (taskId == null || workspaceRoot == null) {
            return;
        }
        try {
            Task task = tasks.find(taskId).filter(this::ownedTask).orElse(null);
            if (task == null) {
                return;
            }
            Path root = workspaceRoot;
            Path taskDir = root.resolve(task.relativePath()).normalize();
            Path dir = taskDir.resolve("files").normalize();
            if (!taskDir.startsWith(root) || !dir.startsWith(taskDir)
                    || !Files.isDirectory(dir)) {
                return;
            }
            Path realRoot = root.toRealPath();
            Path realTaskDir = taskDir.toRealPath();
            Path realDir = dir.toRealPath();
            Path expectedTaskDir = realRoot.resolve(task.relativePath()).normalize();
            if (!realTaskDir.startsWith(realRoot) || !realTaskDir.equals(expectedTaskDir)) {
                return;
            }
            // files 目录本身必须是任务目录下真实目录，不能是指向其他项目/任务的符号链接。
            Path expectedFiles = realTaskDir.resolve("files").normalize();
            if (!realDir.equals(expectedFiles)) {
                return;
            }
            java.util.PriorityQueue<String> smallest =
                    new java.util.PriorityQueue<>(java.util.Comparator.reverseOrder());
            try (var paths = Files.walk(realDir)) {
                paths.filter(path -> Files.isRegularFile(path, java.nio.file.LinkOption.NOFOLLOW_LINKS))
                        .forEach(file -> {
                            String relative = relativePath(realDir, file);
                            if (smallest.size() < ARTIFACT_MAX) {
                                smallest.add(relative);
                            } else if (relative.compareTo(smallest.peek()) < 0) {
                                smallest.poll();
                                smallest.add(relative);
                            }
                        });
            }
            List<String> relativeFiles = new ArrayList<>(smallest);
            java.util.Collections.sort(relativeFiles);
            for (String relative : relativeFiles) {
                String eventId = DeterministicIds.artifactEventId(
                        active.session.sessionId(), relative);
                if (events.findByEventId(eventId).isPresent()) {
                    continue;
                }
                Map<String, Object> payload = new LinkedHashMap<>();
                payload.put("turnId", active.turnId);
                payload.put("path", relative);
                recorder.append(active.session.sessionId(), taskId,
                        SessionEventType.ARTIFACT_CREATED, payload,
                        active.commandId, active.correlationId, eventId);
            }
        } catch (IOException | RuntimeException failure) {
            log.warn("artifact scan failed session={}: {}",
                    active.session.sessionId(), failure.getClass().getSimpleName());
        }
    }

    private static String relativePath(Path root, Path file) {
        return root.relativize(file).toString().replace('\\', '/');
    }
}
