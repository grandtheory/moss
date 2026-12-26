package io.github.grandtheory.moss.projectagent.ops;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.projectagent.api.CommandContext;
import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.api.OperationOutcome;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.gateway.GatewayClient;
import io.github.grandtheory.moss.projectagent.gateway.GatewaySender;

/**
 * 命令分发：帧预检 → connection/epoch 校验 → commandId 去重 → ack → operation 执行
 * → result（成功/失败信封）→ afterResult 冲刷事件。
 */
public final class CommandDispatcher {

    private static final Logger log = LoggerFactory.getLogger(CommandDispatcher.class);
    private static final int CACHE_MAX = 1024;
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);

    private final SourceRefPolicy policy;
    private final ProjectAgentOperations operations;
    private final GatewaySender sender;
    private final Clock clock;
    private final Executor executor;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, CachedResult> completed =
            new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, InFlight> inProgress = new HashMap<>();
    private final Object shutdownMonitor = new Object();
    private volatile boolean shuttingDown;
    private int activeCommands;

    public CommandDispatcher(SourceRefPolicy policy, ProjectAgentOperations operations,
                             GatewaySender sender, Clock clock) {
        this(policy, operations, sender, clock,
                runnable -> Thread.ofVirtual().name("v44-command").start(runnable));
    }

    public CommandDispatcher(SourceRefPolicy policy, ProjectAgentOperations operations,
                             GatewaySender sender, Clock clock, Executor executor) {
        this.policy = policy;
        this.operations = operations;
        this.sender = sender;
        this.clock = clock;
        this.executor = executor;
    }

    /** 接收一条 command 帧；除帧级错误外都先 ack，再异步执行并返回 result。 */
    public void handleCommand(Map<String, Object> frame) {
        Object rawCorrelation = frame.get("correlationId");
        String correlationId = rawCorrelation instanceof String text && !text.isBlank()
                ? text : null;
        String commandId = frame.get("commandId") instanceof String text && !text.isBlank()
                ? text : null;
        if ((commandId != null && commandId.length() > 256)
                || (correlationId != null && correlationId.length() > 256)) {
            sendError(ErrorCodes.VALIDATION, "commandId/correlationId 长度不能超过 256",
                    correlationId != null && correlationId.length() <= 256 ? correlationId : null,
                    commandId != null && commandId.length() <= 256 ? commandId : null);
            return;
        }
        if (shuttingDown) {
            sendError(ErrorCodes.UNAVAILABLE, "实例正在关闭", correlationId, commandId);
            return;
        }
        String connectionId = frame.get("connectionId") instanceof String text && !text.isBlank()
                ? text : null;
        Long epoch = integerValue(frame.get("epoch"));
        String operation = frame.get("operation") instanceof String text && !text.isBlank()
                ? text : null;
        if (commandId == null || connectionId == null || epoch == null || epoch < 1
                || operation == null) {
            sendError(ErrorCodes.VALIDATION, "commandId/connectionId/epoch/operation/args 非法",
                    correlationId, commandId);
            return;
        }
        if (!(frame.get("args") instanceof Map<?, ?> rawArgs)) {
            sendError(ErrorCodes.VALIDATION, "args 必须是 JSON object",
                    correlationId, commandId);
            return;
        }
        Map<String, Object> args = new HashMap<>();
        for (Map.Entry<?, ?> entry : rawArgs.entrySet()) {
            if (!(entry.getKey() instanceof String key)) {
                sendError(ErrorCodes.VALIDATION, "args 的键必须是字符串",
                        correlationId, commandId);
                return;
            }
            args.put(key, entry.getValue());
        }
        if (!sender.isCurrent(connectionId, epoch)) {
            sendError(ErrorCodes.CONFLICT, "connectionId/epoch 不是当前连接",
                    correlationId, commandId);
            return;
        }
        String sourceRef = frame.get("sourceRef") instanceof String text ? text : null;
        Object rawDeadline = frame.get("deadlineAt");

        // 与 beginShutdown 在同一监护锁内完成「检查 + 占用」，关闭方 awaitIdle 不会漏掉已通过检查的命令。
        synchronized (shutdownMonitor) {
            if (shuttingDown) {
                sendError(ErrorCodes.UNAVAILABLE, "实例正在关闭", correlationId, commandId);
                return;
            }
            activeCommands++;
        }
        boolean slotOwnedByCommand = true;
        try {
            OperationException policyFailure = policyFailure(operation, sourceRef);
            if (policyFailure != null) {
                // 可见性/策略检查先于 commandId 缓存重放，避免换 sourceRef 复用 commandId 拿到别人的结果。
                sendAck(commandId, connectionId, epoch);
                sendResult(commandId, correlationId, connectionId, epoch,
                        failureBody(policyFailure, correlationId), policyFailure);
                return;
            }
            CachedResult replay;
            boolean duplicateInProgress = false;
            InFlight mismatch = null;
            synchronized (cacheLock) {
                purgeExpired();
                replay = completed.get(commandId);
                if (replay != null) {
                    if (!replay.operation.equals(operation)
                            || !java.util.Objects.equals(replay.sourceRef, sourceRef)) {
                        mismatch = new InFlight(replay.operation, replay.sourceRef);
                        replay = null;
                    }
                } else {
                    InFlight existing = inProgress.get(commandId);
                    if (existing != null) {
                        if (existing.operation.equals(operation)
                                && java.util.Objects.equals(existing.sourceRef, sourceRef)) {
                            duplicateInProgress = true;
                        } else {
                            mismatch = existing;
                        }
                    } else {
                        inProgress.put(commandId, new InFlight(operation, sourceRef));
                    }
                }
            }
            if (replay != null) {
                try {
                    operations.requireLiveIdentity();
                } catch (RuntimeException failure) {
                    OperationException error = CommandErrors.map(failure);
                    sendResult(commandId, correlationId, connectionId, epoch,
                            failureBody(error, correlationId), error);
                    return;
                }
                sendResult(commandId, replay.correlationId, connectionId, epoch,
                        replay.body, replay.error);
                return;
            }
            if (mismatch != null) {
                OperationException conflict = new OperationException(ErrorCodes.CONFLICT,
                        "commandId 已被其他请求占用", false, null);
                sendAck(commandId, connectionId, epoch);
                sendResult(commandId, correlationId, connectionId, epoch,
                        failureBody(conflict, correlationId), conflict);
                return;
            }
            if (duplicateInProgress) {
                sendAck(commandId, connectionId, epoch);
                return;
            }

            sendAck(commandId, connectionId, epoch);
            try {
                executor.execute(() -> execute(commandId, connectionId, epoch, operation, args,
                        correlationId, sourceRef, rawDeadline));
                slotOwnedByCommand = false;
            } catch (RuntimeException rejected) {
                synchronized (cacheLock) {
                    inProgress.remove(commandId);
                }
                OperationException error = new OperationException(ErrorCodes.UNAVAILABLE,
                        "命令执行器不可用", true, null);
                cache(commandId, new CachedResult(operation, sourceRef, correlationId,
                        failureBody(error, correlationId), error, clock.now()));
                sendResult(commandId, correlationId, connectionId, epoch,
                        failureBody(error, correlationId), error);
            }
        } finally {
            if (slotOwnedByCommand) {
                releaseSlot();
            }
        }
    }

    private void execute(String commandId, String connectionId, long epoch, String operation,
                         Map<String, Object> args, String correlationId, String sourceRef,
                         Object rawDeadline) {
        try {
            OperationOutcome outcome;
            try {
                OperationException policyFailure = policyFailure(operation, sourceRef);
                if (policyFailure != null) {
                    throw policyFailure;
                }
                Instant deadline = parseDeadline(rawDeadline);
                if (deadline != null && !deadline.isAfter(clock.now())) {
                    throw new OperationException(ErrorCodes.TIMEOUT,
                            "命令已超过 deadlineAt", true, null);
                }
                CommandContext context = new CommandContext(
                        sourceRef, commandId, correlationId, deadline);
                outcome = operations.invoke(operation, args, context);
            } catch (Throwable failure) {
                OperationException error = CommandErrors.map(failure);
                if (!(failure instanceof OperationException)) {
                    log.warn("operation failed command={} operation={} sourceRef={} code={} cause={}",
                            commandId, operation, sourceRef, error.code(),
                            failure.getClass().getSimpleName());
                } else {
                    log.debug("operation rejected command={} operation={} sourceRef={} code={}",
                            commandId, operation, sourceRef, error.code());
                }
                Map<String, Object> body = failureBody(error, correlationId);
                cache(commandId, new CachedResult(operation, sourceRef, correlationId, body, error, clock.now()));
                sendResult(commandId, correlationId, connectionId, epoch, body, error);
                return;
            }
            Map<String, Object> body = successBody(outcome, correlationId);
            OperationException resultError = null;
            if (!fitsFrame(resultFrame(commandId, correlationId, connectionId, epoch,
                    body, null))) {
                resultError = new OperationException(ErrorCodes.VALIDATION,
                        "result 超过 256KiB 帧上限，请减小 limit 或过滤条件",
                        false, Map.of("maxFrameBytes", GatewayClient.MAX_FRAME_BYTES));
                body = failureBody(resultError, correlationId);
            }
            cache(commandId, new CachedResult(operation, sourceRef, correlationId, body, resultError, clock.now()));
            sendResult(commandId, correlationId, connectionId, epoch, body, resultError);
            if (outcome.afterResult() != null) {
                try {
                    outcome.afterResult().run();
                } catch (RuntimeException failure) {
                    log.warn("afterResult failed command={} operation={}: {}",
                            commandId, operation, failure.getMessage());
                }
            }
        } finally {
            synchronized (cacheLock) {
                inProgress.remove(commandId);
            }
            releaseSlot();
        }
    }

    private OperationException policyFailure(String operation, String sourceRef) {
        if (!policy.isKnown(operation)) {
            return ErrorCodes.error(ErrorCodes.UNSUPPORTED,
                    "未知 operation: " + operation);
        }
        if (!policy.canInvoke(sourceRef, operation)) {
            return ErrorCodes.error(ErrorCodes.FORBIDDEN,
                    "当前 sourceRef 不可调用该 operation");
        }
        return null;
    }

    private void releaseSlot() {
        synchronized (shutdownMonitor) {
            activeCommands--;
            shutdownMonitor.notifyAll();
        }
    }

    /** 停止接受新命令并等待已受理命令收口（调用方控制宽限时间）。 */
    public void beginShutdown() {
        synchronized (shutdownMonitor) {
            shuttingDown = true;
        }
    }

    public boolean awaitIdle(Duration timeout) {
        long deadline = System.nanoTime()
                + (timeout == null ? 0L : Math.max(0L, timeout.toNanos()));
        synchronized (shutdownMonitor) {
            while (activeCommands > 0) {
                long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                try {
                    shutdownMonitor.wait(
                            Math.max(1L, Math.min(50L, remaining / 1_000_000L)));
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return activeCommands == 0;
                }
            }
            return true;
        }
    }

    private static boolean fitsFrame(Map<String, Object> frame) {
        try {
            return JsonSupport.toJson(frame).getBytes(StandardCharsets.UTF_8).length
                    <= GatewayClient.MAX_FRAME_BYTES;
        } catch (RuntimeException invalid) {
            return false;
        }
    }

    private Map<String, Object> successBody(OperationOutcome outcome, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accepted", true);
        body.put("result", outcome.payload());
        if (correlationId != null) {
            body.put("correlationId", correlationId);
        }
        return body;
    }

    private Map<String, Object> failureBody(OperationException error, String correlationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("accepted", false);
        body.put("error", error.errorMap());
        if (correlationId != null) {
            body.put("correlationId", correlationId);
        }
        return body;
    }

    private void sendAck(String commandId, String connectionId, long epoch) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "ack");
        frame.put("commandId", commandId);
        frame.put("accepted", true);
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        sender.sendFrame(frame);
    }

    private void sendResult(String commandId, String correlationId, String connectionId,
                            long epoch, Map<String, Object> body, OperationException error) {
        Map<String, Object> frame = resultFrame(commandId, correlationId, connectionId, epoch,
                body, error);
        if (!sender.sendFrame(frame)) {
            log.debug("result frame not sent command={} connection={}", commandId, connectionId);
        }
    }

    private static Map<String, Object> resultFrame(String commandId, String correlationId,
                                                   String connectionId, long epoch,
                                                   Map<String, Object> body,
                                                   OperationException error) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "result");
        frame.put("commandId", commandId);
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        if (error != null) {
            Map<String, Object> topError = new LinkedHashMap<>();
            topError.put("code", error.code());
            topError.put("message", CommandErrors.truncate(error.getMessage()));
            frame.put("error", topError);
        }
        frame.put("result", body);
        return frame;
    }

    private void sendError(String code, String message, String correlationId,
                           String commandId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "error");
        frame.put("code", code);
        frame.put("message", message);
        frame.put("retryable", ErrorCodes.defaultRetryable(code));
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        if (commandId != null) {
            frame.put("commandId", commandId);
        }
        String currentConnection = sender.currentConnectionId();
        Long currentEpoch = sender.currentEpoch();
        if (currentConnection != null && currentEpoch != null) {
            frame.put("connectionId", currentConnection);
            frame.put("epoch", currentEpoch);
        }
        sender.sendFrame(frame);
    }

    private void cache(String commandId, CachedResult result) {
        synchronized (cacheLock) {
            completed.put(commandId, result);
            purgeExpired();
            while (completed.size() > CACHE_MAX) {
                Iterator<String> iterator = completed.keySet().iterator();
                if (!iterator.hasNext()) {
                    break;
                }
                iterator.next();
                iterator.remove();
            }
        }
    }

    private void purgeExpired() {
        Instant cutoff = clock.now().minus(CACHE_TTL);
        Iterator<Map.Entry<String, CachedResult>> iterator = completed.entrySet().iterator();
        while (iterator.hasNext()) {
            if (iterator.next().getValue().completedAt.isBefore(cutoff)) {
                iterator.remove();
            }
        }
    }

    private static Instant parseDeadline(Object rawDeadline) {
        if (rawDeadline == null) {
            return null;
        }
        if (!(rawDeadline instanceof String text) || text.isBlank()) {
            throw ErrorCodes.error(ErrorCodes.VALIDATION, "deadlineAt 必须是 RFC3339 时间");
        }
        try {
            return Instant.parse(text);
        } catch (DateTimeParseException invalid) {
            throw ErrorCodes.error(ErrorCodes.VALIDATION, "deadlineAt 不是 RFC3339 时间");
        }
    }

    private static Long integerValue(Object value) {
        if (value instanceof Integer n) {
            return n.longValue();
        }
        if (value instanceof Long n) {
            return n;
        }
        if (value instanceof Short n) {
            return n.longValue();
        }
        if (value instanceof Byte n) {
            return n.longValue();
        }
        return null;
    }

    private record CachedResult(String operation, String sourceRef, String correlationId,
                                Map<String, Object> body, OperationException error,
                                Instant completedAt) {
    }

    private record InFlight(String operation, String sourceRef) {
    }
}
