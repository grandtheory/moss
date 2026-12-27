package io.github.grandtheory.moss.projectagent.ops;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.grandtheory.lattice.sdk.LatticeProtocol;
import cn.grandtheory.lattice.sdk.node.CommandDecision;
import cn.grandtheory.lattice.sdk.node.CommandHandler;
import cn.grandtheory.lattice.sdk.node.CommandReply;
import cn.grandtheory.lattice.sdk.node.NodeCommandRequest;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.projectagent.api.CommandContext;
import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.api.OperationOutcome;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;

/**
 * 命令适配：通过 Lattice SDK CommandHandler/beforeAck 保留 v44 幂等与结果信封语义，
 * 帧级校验、ack/result 发送与 afterResult 顺序由 SDK 负责。
 */
public final class CommandDispatcher implements CommandHandler {

    private static final Logger log = LoggerFactory.getLogger(CommandDispatcher.class);
    private static final int CACHE_MAX = 1024;
    private static final Duration CACHE_TTL = Duration.ofMinutes(10);
    private static final int MAX_WIRE_CONNECTION_ID_LENGTH = 256;
    private static final int MAX_FRAME_BYTES = LatticeProtocol.MAX_FRAME_BYTES;
    private static final int RELAY_HEADROOM_BYTES = 1024;

    private final SourceRefPolicy policy;
    private final ProjectAgentOperations operations;
    private final Clock clock;
    private final Object cacheLock = new Object();
    private final LinkedHashMap<String, CachedResult> completed =
            new LinkedHashMap<>(64, 0.75f, true);
    private final Map<String, InFlight> inProgress = new LinkedHashMap<>();
    private final Map<NodeCommandRequest, Boolean> admittedRequests = new IdentityHashMap<>();
    private final Object shutdownMonitor = new Object();
    private volatile boolean shuttingDown;
    private int activeCommands;

    public CommandDispatcher(SourceRefPolicy policy, ProjectAgentOperations operations,
                             Clock clock) {
        this.policy = policy;
        this.operations = operations;
        this.clock = clock;
    }

    /**
     * 在 SDK 发送 ack 之前决定策略/缓存/在途重投语义：
     * 终态重复投递只重发缓存 result；执行中重复投递只 ack；关闭窗口返回失败 result。
     */
    @Override
    public CommandDecision beforeAck(NodeCommandRequest request) {
        if (isShuttingDown()) {
            return resultOnlyCounted(failureReply(
                    ErrorCodes.error(ErrorCodes.UNAVAILABLE, "实例正在关闭"),
                    request.correlationId()));
        }
        if (policyFailure(request.operation(), request.sourceRef()) != null) {
            return ackAndHandleCounted(request);
        }
        CachedResult replay;
        synchronized (cacheLock) {
            purgeExpired();
            replay = completed.get(request.commandId());
            if (replay != null) {
                if (!replay.operation.equals(request.operation())
                        || !Objects.equals(replay.sourceRef, request.sourceRef())) {
                    return ackAndHandleCounted(request);
                }
            } else {
                InFlight existing = inProgress.get(request.commandId());
                if (existing != null) {
                    if (existing.operation.equals(request.operation())
                            && Objects.equals(existing.sourceRef, request.sourceRef())) {
                        return CommandDecision.ackOnly();
                    }
                    return ackAndHandleCounted(request);
                }
            }
        }
        if (replay != null) {
            final CachedResult cached = replay;
            // 先占用 activeCommands，避免 DB 活性检查期间 close 误判空闲丢 result。
            return resultOnlyCounted(() -> {
                try {
                    operations.requireLiveIdentity();
                } catch (RuntimeException failure) {
                    return failureReply(CommandErrors.map(failure), request.correlationId());
                }
                return cachedReply(cached);
            });
        }
        return ackAndHandleCounted(request);
    }

    private CommandDecision ackAndHandleCounted(NodeCommandRequest request) {
        synchronized (shutdownMonitor) {
            activeCommands++;
            admittedRequests.put(request, Boolean.TRUE);
        }
        return CommandDecision.ackAndHandle();
    }

    @Override
    public CommandReply handle(NodeCommandRequest request) {
        boolean admitted;
        synchronized (shutdownMonitor) {
            admitted = admittedRequests.remove(request) != null;
            if (!admitted) {
                activeCommands++;
            }
        }
        CommandReply reply;
        try {
            reply = handleAccepted(request, admitted);
        } catch (Throwable failure) {
            log.warn("command handler failed command={} operation={} sourceRef={} cause={}",
                    request.commandId(), request.operation(), request.sourceRef(),
                    failure.getClass().getSimpleName());
            reply = failureReply(ErrorCodes.error(ErrorCodes.INTERNAL, "内部错误"),
                    request.correlationId());
        }
        Runnable existing = reply.afterResult();
        return reply.withAfterResult(() -> {
            try {
                if (existing != null) {
                    existing.run();
                }
            } finally {
                commandFinished();
            }
        });
    }

    private CommandReply handleAccepted(NodeCommandRequest request, boolean admitted) {
        if (!admitted && isShuttingDown()) {
            return failureReply(ErrorCodes.error(ErrorCodes.UNAVAILABLE, "实例正在关闭"),
                    request.correlationId());
        }
        OperationException policyFailure =
                policyFailure(request.operation(), request.sourceRef());
        if (policyFailure != null) {
            return failureReply(policyFailure, request.correlationId());
        }
        CachedResult replay;
        InFlight existing = null;
        InFlight mine = null;
        synchronized (cacheLock) {
            purgeExpired();
            replay = completed.get(request.commandId());
            if (replay != null) {
                if (!replay.operation.equals(request.operation())
                        || !Objects.equals(replay.sourceRef, request.sourceRef())) {
                    return failureReply(conflictError(), request.correlationId());
                }
            } else {
                InFlight current = inProgress.get(request.commandId());
                if (current != null) {
                    if (!current.operation.equals(request.operation())
                            || !Objects.equals(current.sourceRef, request.sourceRef())) {
                        return failureReply(conflictError(), request.correlationId());
                    }
                    existing = current;
                } else {
                    mine = new InFlight(request.operation(), request.sourceRef());
                    inProgress.put(request.commandId(), mine);
                }
            }
        }
        if (replay != null) {
            try {
                operations.requireLiveIdentity();
            } catch (RuntimeException failure) {
                return failureReply(CommandErrors.map(failure), request.correlationId());
            }
            return cachedReply(replay);
        }
        if (existing != null) {
            return awaitInFlight(existing, request.correlationId());
        }
        return execute(request, mine);
    }

    private CommandReply execute(NodeCommandRequest request, InFlight mine) {
        CommandReply reply;
        try {
            reply = executeAccepted(request);
        } catch (Throwable failure) {
            log.warn("command execution failed command={} operation={} sourceRef={} cause={}",
                    request.commandId(), request.operation(), request.sourceRef(),
                    failure.getClass().getSimpleName());
            OperationException error = ErrorCodes.error(ErrorCodes.INTERNAL, "内部错误");
            Map<String, Object> body = failureBody(error, request.correlationId());
            cache(request.commandId(), new CachedResult(request.operation(), request.sourceRef(),
                    request.correlationId(), body, error, false, clock.now()));
            reply = replyFor(error, body);
        }
        finishInFlight(request.commandId(), mine, reply);
        return reply;
    }

    private CommandReply executeAccepted(NodeCommandRequest request) {
        String commandId = request.commandId();
        String operation = request.operation();
        String sourceRef = request.sourceRef();
        String correlationId = request.correlationId();
        OperationOutcome outcome;
        try {
            OperationException policyFailure = policyFailure(operation, sourceRef);
            if (policyFailure != null) {
                throw policyFailure;
            }
            Instant deadline = request.deadlineAt();
            if (deadline != null && !deadline.isAfter(clock.now())) {
                throw new OperationException(ErrorCodes.TIMEOUT, "命令已超过 deadlineAt", true, null);
            }
            CommandContext context = new CommandContext(
                    sourceRef, commandId, correlationId, deadline);
            outcome = operations.invoke(operation, request.args(), context);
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
            cache(commandId, new CachedResult(operation, sourceRef, correlationId, body,
                    error, false, clock.now()));
            return replyFor(error, body);
        }
        Map<String, Object> body = successBody(outcome, correlationId);
        OperationException resultError = null;
        if (!fitsResultFrame(commandId, correlationId, body, null)) {
            resultError = new OperationException(ErrorCodes.VALIDATION,
                    "result 超过 256KiB 帧上限，请减小 limit 或过滤条件", false,
                    Map.of("maxFrameBytes", MAX_FRAME_BYTES));
            body = failureBody(resultError, correlationId);
        }
        cache(commandId, new CachedResult(operation, sourceRef, correlationId, body,
                resultError, resultError == null, clock.now()));
        CommandReply reply = resultError == null
                ? CommandReply.success(body)
                : CommandReply.failure(resultError.code(),
                        CommandErrors.truncate(resultError.getMessage()),
                        resultError.retryable(), body);
        if (outcome.afterResult() != null) {
            reply = reply.withAfterResult(outcome.afterResult());
        }
        return reply;
    }

    private CommandReply awaitInFlight(InFlight existing, String correlationId) {
        try {
            return existing.future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return failureReply(ErrorCodes.error(ErrorCodes.INTERNAL, "命令等待被中断"),
                    correlationId);
        } catch (ExecutionException failure) {
            Throwable cause = failure.getCause();
            return failureReply(CommandErrors.map(cause == null ? failure : cause), correlationId);
        }
    }

    private void finishInFlight(String commandId, InFlight mine, CommandReply reply) {
        synchronized (cacheLock) {
            if (mine != null) {
                inProgress.remove(commandId, mine);
            }
        }
        if (mine != null) {
            // 并发窗口内的重复命令等待同一结果，但 afterResult 只能随首次返回的 reply 执行一次。
            mine.future.complete(withoutAfterResult(reply));
        }
    }

    static CommandReply withoutAfterResult(CommandReply reply) {
        if (reply.afterResult() == null) {
            return reply;
        }
        if (!reply.failed()) {
            return CommandReply.success(reply.result());
        }
        Object retryable = reply.error() == null ? null : reply.error().get("retryable");
        return CommandReply.failure(reply.errorCode(), reply.errorMessage(),
                Boolean.TRUE.equals(retryable), reply.result());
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

    private static OperationException conflictError() {
        return new OperationException(ErrorCodes.CONFLICT,
                "commandId 已被其他请求占用", false, null);
    }

    /** RESULT_ONLY 决策仍要等 SDK 发送 result 并执行 afterResult 后才算收口。 */
    private CommandDecision resultOnlyCounted(CommandReply reply) {
        return resultOnlyCounted(() -> reply);
    }

    private CommandDecision resultOnlyCounted(Supplier<CommandReply> replySupplier) {
        synchronized (shutdownMonitor) {
            activeCommands++;
        }
        CommandReply reply;
        try {
            reply = replySupplier.get();
        } catch (Throwable failure) {
            reply = failureReply(ErrorCodes.error(ErrorCodes.INTERNAL, "内部错误"), null);
        }
        return CommandDecision.resultOnly(reply.withAfterResult(this::commandFinished));
    }

    private void commandFinished() {
        synchronized (shutdownMonitor) {
            activeCommands = Math.max(0, activeCommands - 1);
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

    private boolean isShuttingDown() {
        synchronized (shutdownMonitor) {
            return shuttingDown;
        }
    }

    private boolean fitsResultFrame(String commandId, String correlationId,
                                    Map<String, Object> body, OperationException error) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "result");
        frame.put("commandId", commandId);
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        frame.put("connectionId", "\u0001".repeat(MAX_WIRE_CONNECTION_ID_LENGTH));
        frame.put("epoch", Long.MAX_VALUE);
        if (error != null) {
            Map<String, Object> topError = new LinkedHashMap<>();
            topError.put("code", error.code());
            topError.put("message", CommandErrors.truncate(error.getMessage()));
            topError.put("retryable", error.retryable());
            frame.put("error", topError);
        }
        frame.put("result", body);
        try {
            int bytes = JsonSupport.toJson(frame).getBytes(StandardCharsets.UTF_8).length;
            return bytes <= MAX_FRAME_BYTES - RELAY_HEADROOM_BYTES;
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

    private CommandReply failureReply(OperationException error, String correlationId) {
        return replyFor(error, failureBody(error, correlationId));
    }

    private static CommandReply replyFor(OperationException error, Map<String, Object> body) {
        return CommandReply.failure(error.code(), CommandErrors.truncate(error.getMessage()),
                error.retryable(), body);
    }

    private static CommandReply cachedReply(CachedResult cached) {
        if (cached.success) {
            return CommandReply.success(cached.body);
        }
        OperationException error = cached.error == null
                ? ErrorCodes.error(ErrorCodes.INTERNAL, "内部错误") : cached.error;
        return CommandReply.failure(error.code(), CommandErrors.truncate(error.getMessage()),
                error.retryable(), cached.body);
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

    private record CachedResult(String operation, String sourceRef, String correlationId,
                                Map<String, Object> body, OperationException error,
                                boolean success, Instant completedAt) {
    }

    private static final class InFlight {
        final String operation;
        final String sourceRef;
        final CompletableFuture<CommandReply> future = new CompletableFuture<>();

        InFlight(String operation, String sourceRef) {
            this.operation = operation;
            this.sourceRef = sourceRef;
        }
    }
}
