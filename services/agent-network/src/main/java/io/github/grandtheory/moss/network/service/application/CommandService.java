package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.service.application.port.AgentTransport;
import io.github.grandtheory.moss.network.service.application.port.CommandStore;
import io.github.grandtheory.moss.network.service.domain.AgentCommand;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.CommandFrame;
import io.github.grandtheory.moss.network.service.domain.CommandRequest;
import io.github.grandtheory.moss.network.service.domain.CommandResult;
import io.github.grandtheory.moss.network.service.domain.CommandStatus;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.ResultNotice;
import io.github.grandtheory.moss.network.service.domain.RouteTarget;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

public final class CommandService {
    private static final System.Logger LOG = System.getLogger(CommandService.class.getName());
    private static final int RESULT_CACHE_LIMIT = 10_000;
    private static final int COMMAND_LOCK_STRIPES = 64;
    private final AgentDirectory directory;
    private final CommandStore commands;
    private final AgentTransport transport;
    private final AuditService audit;
    private final Clock clock;
    private final Duration defaultTimeout;
    private final Object[] commandLocks = new Object[COMMAND_LOCK_STRIPES];
    private final Map<String, CompletableFuture<CommandResult>> pending = new ConcurrentHashMap<>();
    private final Map<String, CommandResult> resultCache = Collections.synchronizedMap(
            new LinkedHashMap<>(64, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, CommandResult> eldest) {
                    return size() > RESULT_CACHE_LIMIT;
                }
            });

    public CommandService(AgentDirectory directory, CommandStore commands, AgentTransport transport,
                          AuditService audit, Clock clock, Duration defaultTimeout) {
        this.directory = directory;
        this.commands = commands;
        this.transport = transport;
        this.audit = audit;
        this.clock = clock;
        this.defaultTimeout = defaultTimeout;
        for (int i = 0; i < commandLocks.length; i++) {
            commandLocks[i] = new Object();
        }
    }

    private Object lockFor(String commandId) {
        return commandLocks[Math.floorMod(commandId.hashCode(), commandLocks.length)];
    }

    private <T> T withCommandLocks(Collection<String> commandIds, Supplier<T> action) {
        TreeSet<Integer> indices = new TreeSet<>();
        for (String commandId : commandIds) {
            indices.add(Math.floorMod(commandId.hashCode(), commandLocks.length));
        }
        List<Object> locks = indices.stream().map(index -> commandLocks[index]).toList();
        return withLocks(locks, 0, action);
    }

    private static <T> T withLocks(List<Object> locks, int index, Supplier<T> action) {
        if (index >= locks.size()) {
            return action.get();
        }
        synchronized (locks.get(index)) {
            return withLocks(locks, index + 1, action);
        }
    }

    private static void safeAudit(Runnable action) {
        try {
            action.run();
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING, "audit append failed after command state transition", exception);
        }
    }

    public CommandResult submitAndWait(CommandRequest request, String sourceRef, String sourceAgentId,
                                       String source, Duration timeout) {
        return submit(request, sourceRef, sourceAgentId, source, true, timeout);
    }

    public CommandResult submitAsync(CommandRequest request, String sourceRef, String sourceAgentId,
                                     String source) {
        return submit(request, sourceRef, sourceAgentId, source, false, null);
    }

    private CommandResult submit(CommandRequest request, String sourceRef, String sourceAgentId,
                                 String source, boolean wait, Duration timeout) {
        AgentInstance targetInstance = directory.find(request.targetAgentId())
                .filter(AgentInstance::active)
                .orElse(null);
        if (targetInstance == null) {
            audit.safeAppend("COMMAND_REJECT", AuditDecision.REJECTED, "target agent not found", sourceRef,
                    null, null, null, request.correlationId(), source, null, null, Map.of());
            throw new NetworkException(NetworkErrorCode.NOT_FOUND, "target agent not found");
        }
        Instant now = clock.instant();
        String requestHash = request.idempotencyKey() == null ? null : RequestHashing.hash(request);
        if (request.idempotencyKey() != null) {
            AgentCommand existing = commands.findIdempotent(sourceRef, targetInstance.agentId(),
                    request.idempotencyKey()).orElse(null);
            if (existing != null) {
                return duplicate(existing, requestHash, sourceRef, request.correlationId(), source);
            }
        }
        Instant deadline = request.deadlineAt() == null ? now.plus(defaultTimeout) : request.deadlineAt();
        if (!deadline.isAfter(now)) {
            audit.safeAppend("COMMAND_REJECT", AuditDecision.REJECTED, "deadline must be in the future", sourceRef,
                    targetInstance.agentId(), null, null, request.correlationId(), source, null, null, Map.of());
            throw new NetworkException(NetworkErrorCode.VALIDATION, "deadline must be in the future");
        }
        RouteTarget target = transport.resolve(targetInstance.agentId()).orElse(null);
        if (target == null) {
            audit.safeAppend("COMMAND_REJECT", AuditDecision.REJECTED, "target agent offline", sourceRef,
                    targetInstance.agentId(), null, null, request.correlationId(), source, null, null,
                    Map.of("errorCode", NetworkErrorCode.UNAVAILABLE.wire()));
            throw new NetworkException(NetworkErrorCode.UNAVAILABLE, "target agent offline");
        }
        String commandId = "cmd-" + UUID.randomUUID();
        AgentCommand command = new AgentCommand(commandId, request.correlationId(), request.idempotencyKey(),
                sourceRef, sourceAgentId, targetInstance.agentId(), request.operation(), requestHash,
                CommandStatus.ACCEPTED, null, null, 1, null, null, now, null, null, null, deadline);
        try {
            commands.save(command);
        } catch (NetworkException exception) {
            if (exception.code() == NetworkErrorCode.CONFLICT && request.idempotencyKey() != null) {
                AgentCommand existing = commands.findIdempotent(sourceRef, targetInstance.agentId(),
                        request.idempotencyKey()).orElse(null);
                if (existing != null) {
                    return duplicate(existing, requestHash, sourceRef, request.correlationId(), source);
                }
            }
            throw exception;
        }
        audit.safeAppend("COMMAND_ACCEPT", AuditDecision.ACCEPTED, null, sourceRef, targetInstance.agentId(),
                null, commandId, request.correlationId(), source, null, null, Map.of());
        CompletableFuture<CommandResult> future = wait ? new CompletableFuture<>() : null;
        CommandFrame frame = new CommandFrame(commandId, request.correlationId(), request.idempotencyKey(),
                sourceRef, sourceAgentId, targetInstance.agentId(), request.operation(), request.args(),
                request.headers(), deadline);
        synchronized (lockFor(commandId)) {
            Instant routeNow = clock.instant();
            if (!deadline.isAfter(routeNow)) {
                commands.completeAll(List.of(commandId), CommandStatus.UNKNOWN, null,
                        NetworkErrorCode.UNKNOWN.wire(), routeNow);
                resultCache.put(commandId, new CommandResult(commandId, request.correlationId(),
                        CommandStatus.UNKNOWN, false, Map.of(), NetworkErrorCode.UNKNOWN.wire(),
                        "deadline exceeded", null));
                safeAudit(() -> audit.safeAppend("COMMAND_TIMEOUT", AuditDecision.REJECTED,
                        "deadline exceeded before routing", sourceRef, targetInstance.agentId(), null,
                        commandId, request.correlationId(), source, null, null,
                        Map.of("errorCode", NetworkErrorCode.UNKNOWN.wire())));
                throw new NetworkException(NetworkErrorCode.UNKNOWN, "command result unknown");
            }
            AgentCommand routed = command.routed(target.connectionId(), target.epoch(), routeNow);
            if (!commands.update(routed)) {
                AgentCommand current = commands.findById(commandId).orElse(null);
                String status = current == null ? "MISSING" : current.status().name();
                safeAudit(() -> audit.safeAppend("COMMAND_REJECT", AuditDecision.REJECTED,
                        "command reached terminal state before routing", sourceRef,
                        targetInstance.agentId(), null, commandId, request.correlationId(), source, null, null,
                        Map.of("status", status)));
                if (current != null && current.status() == CommandStatus.UNKNOWN) {
                    throw new NetworkException(NetworkErrorCode.UNKNOWN, "command result unknown");
                }
                throw new NetworkException(NetworkErrorCode.CONFLICT,
                        "command reached terminal state before routing");
            }
            Instant sendNow = clock.instant();
            if (!deadline.isAfter(sendNow)) {
                commands.completeAll(List.of(commandId), CommandStatus.UNKNOWN, null,
                        NetworkErrorCode.UNKNOWN.wire(), sendNow);
                resultCache.put(commandId, new CommandResult(commandId, request.correlationId(),
                        CommandStatus.UNKNOWN, false, Map.of(), NetworkErrorCode.UNKNOWN.wire(),
                        "deadline exceeded", null));
                safeAudit(() -> audit.safeAppend("COMMAND_TIMEOUT", AuditDecision.REJECTED,
                        "deadline exceeded before sending", sourceRef, targetInstance.agentId(), null,
                        commandId, request.correlationId(), source, null, null,
                        Map.of("errorCode", NetworkErrorCode.UNKNOWN.wire())));
                throw new NetworkException(NetworkErrorCode.UNKNOWN, "command result unknown");
            }
            if (future != null) {
                pending.put(commandId, future);
            }
            safeAudit(() -> audit.safeAppend("COMMAND_ROUTE", AuditDecision.FORWARDED, null, sourceRef,
                    targetInstance.agentId(), null, commandId, request.correlationId(), source, null, null,
                    Map.of("connectionId", target.connectionId(), "epoch", target.epoch())));
            try {
                transport.send(frame, target);
            } catch (NetworkException exception) {
                commands.completeAll(List.of(commandId), CommandStatus.FAILED, null,
                        exception.code().wire(), clock.instant());
                resultCache.put(commandId, new CommandResult(commandId, request.correlationId(),
                        CommandStatus.FAILED, false, Map.of(), exception.code().wire(),
                        exception.getMessage(), null));
                pending.remove(commandId);
                safeAudit(() -> audit.safeAppend("COMMAND_DISPATCH", AuditDecision.REJECTED,
                        exception.getMessage(), sourceRef, targetInstance.agentId(), null, commandId,
                        request.correlationId(), source, null, null,
                        Map.of("errorCode", exception.code().wire())));
                throw exception;
            } catch (RuntimeException exception) {
                commands.completeAll(List.of(commandId), CommandStatus.FAILED, null,
                        NetworkErrorCode.INTERNAL.wire(), clock.instant());
                resultCache.put(commandId, new CommandResult(commandId, request.correlationId(),
                        CommandStatus.FAILED, false, Map.of(), NetworkErrorCode.INTERNAL.wire(),
                        exception.getMessage(), null));
                pending.remove(commandId);
                throw new NetworkException(NetworkErrorCode.INTERNAL, exception.getMessage());
            }
        }
        if (!wait) {
            return new CommandResult(commandId, request.correlationId(), CommandStatus.ACCEPTED,
                    false, Map.of(), null);
        }
        try {
            Duration waitFor = timeout == null ? Duration.between(clock.instant(), deadline) : timeout;
            long millis = Math.max(1, Math.min(waitFor.toMillis(), Math.max(1,
                    Duration.between(clock.instant(), deadline).toMillis())));
            return future.get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException exception) {
            CommandResult completed = withCommandLocks(List.of(commandId), () -> {
                pending.remove(commandId);
                List<String> transitioned = commands.completeAll(List.of(commandId), CommandStatus.UNKNOWN, null,
                        NetworkErrorCode.UNKNOWN.wire(), clock.instant());
                if (!transitioned.isEmpty()) {
                    resultCache.put(commandId, new CommandResult(commandId, request.correlationId(),
                            CommandStatus.UNKNOWN, false, Map.of(), NetworkErrorCode.UNKNOWN.wire(),
                            "command result unknown", null));
                } else {
                    AgentCommand current = commands.findById(commandId).orElse(null);
                    if (current != null && (current.status() == CommandStatus.SUCCEEDED
                            || current.status() == CommandStatus.FAILED)) {
                        // Result publication happens under the same lock, so a terminal success/failure
                        // here always has its cached result available.
                        CommandResult cached = resultCache.get(commandId);
                        if (cached != null) {
                            return cached;
                        }
                    }
                }
                return null;
            });
            if (completed != null) {
                return completed;
            }
            safeAudit(() -> audit.safeAppend("COMMAND_TIMEOUT", AuditDecision.REJECTED, "result unknown", sourceRef,
                    targetInstance.agentId(), null, commandId, request.correlationId(), source, null, null,
                    Map.of("errorCode", NetworkErrorCode.UNKNOWN.wire())));
            throw new NetworkException(NetworkErrorCode.UNKNOWN, "command result unknown");
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
            withCommandLocks(List.of(commandId), () -> {
                pending.remove(commandId);
                commands.completeAll(List.of(commandId), CommandStatus.UNKNOWN, null,
                        NetworkErrorCode.UNKNOWN.wire(), clock.instant());
                return null;
            });
            safeAudit(() -> audit.safeAppend("COMMAND_TIMEOUT", AuditDecision.REJECTED, "command interrupted",
                    sourceRef, targetInstance.agentId(), null, commandId, request.correlationId(), source,
                    null, null, Map.of("errorCode", NetworkErrorCode.UNKNOWN.wire())));
            throw new NetworkException(NetworkErrorCode.UNKNOWN, "command interrupted");
        } catch (ExecutionException exception) {
            pending.remove(commandId);
            Throwable cause = exception.getCause();
            if (cause instanceof NetworkException networkException) {
                throw networkException;
            }
            throw new NetworkException(NetworkErrorCode.INTERNAL, "command failed");
        }
    }

    private CommandResult duplicate(AgentCommand existing, String requestHash, String sourceRef,
                                    String correlationId, String source) {
        if (requestHash != null && existing.requestHash() != null
                && !requestHash.equals(existing.requestHash())) {
            audit.safeAppend("COMMAND_REJECT", AuditDecision.REJECTED,
                    "idempotency key reused with different request", sourceRef, existing.targetAgentId(),
                    null, existing.commandId(), correlationId, source, null, null, Map.of());
            throw new NetworkException(NetworkErrorCode.CONFLICT,
                    "idempotency key reused with different request");
        }
        CommandResult cached = resultCache.get(existing.commandId());
        return new CommandResult(existing.commandId(), existing.correlationId(), existing.status(), true,
                cached == null ? Map.of() : cached.result(),
                cached == null ? existing.errorCode() : cached.errorCode(),
                cached == null ? null : cached.errorMessage(),
                existing.resultRef());
    }

    public AgentCommand onAck(String agentId, String connectionId, long epoch, String commandId) {
        return withCommandLocks(List.of(commandId), () -> {
            AgentCommand command = commands.findById(commandId)
                    .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "command not found"));
            if (!command.targetAgentId().equals(agentId)) {
                throw new NetworkException(NetworkErrorCode.VALIDATION, "ack source does not match target");
            }
            if (command.status().terminal()) {
                return command;
            }
            if (command.connectionId() != null && (!command.connectionId().equals(connectionId)
                    || command.epoch() == null || command.epoch() != epoch)) {
                throw new NetworkException(NetworkErrorCode.CONFLICT,
                        "ack connection/epoch does not match routed command");
            }
            if (command.status() == CommandStatus.ACKED) {
                return command;
            }
            if (command.status() != CommandStatus.ROUTED) {
                throw new NetworkException(NetworkErrorCode.CONFLICT,
                        "ack requires a routed command");
            }
            AgentCommand acked = command.acked(connectionId, epoch, clock.instant());
            if (!commands.update(acked)) {
                AgentCommand current = commands.findById(commandId).orElse(command);
                if (current.status().terminal() || current.status() == CommandStatus.ACKED) {
                    return current;
                }
                throw new NetworkException(NetworkErrorCode.CONFLICT, "command state changed concurrently");
            }
            audit.safeAppend("COMMAND_ACK", AuditDecision.ACCEPTED, null, command.sourceRef(), agentId,
                    null, commandId, command.correlationId(), "WSS", null, null, Map.of());
            return acked;
        });
    }

    public List<AgentCommand> onResult(String agentId, String connectionId, long epoch, ResultNotice notice) {
        Instant now = clock.instant();
        if (notice.commandIds().isEmpty()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION,
                    "result must reference at least one command");
        }
        CompletionOutcome outcome = withCommandLocks(notice.commandIds(), () -> {
            Map<String, AgentCommand> byId = new LinkedHashMap<>();
            for (String commandId : notice.commandIds()) {
                AgentCommand command = commands.findById(commandId).orElse(null);
                if (command == null || !command.targetAgentId().equals(agentId)
                        || command.connectionId() == null || !command.connectionId().equals(connectionId)
                        || command.epoch() == null || command.epoch() != epoch) {
                    throw new NetworkException(NetworkErrorCode.CONFLICT,
                            "result references command not routed to this connection");
                }
                byId.put(commandId, command);
            }
            CommandStatus terminal = notice.errorCode() == null ? CommandStatus.SUCCEEDED : CommandStatus.FAILED;
            List<String> transitionedIds = commands.completeAll(byId.keySet(), terminal, notice.resultId(),
                    notice.errorCode(), now);
            Set<String> transitioned = new LinkedHashSet<>(transitionedIds);
            List<AgentCommand> updated = commands.findByIds(byId.keySet());
            if (transitioned.isEmpty()) {
                // Duplicate/late result: terminal state, result cache and source delivery are unchanged.
                return new CompletionOutcome(updated, Map.of());
            }
            Map<String, Object> result = notice.result();
            Map<String, List<String>> commandIdsBySourceAgent = new LinkedHashMap<>();
            for (AgentCommand command : updated) {
                if (!transitioned.contains(command.commandId())) {
                    continue;
                }
                CommandResult completed = new CommandResult(command.commandId(), command.correlationId(),
                        command.status(), false, result, command.errorCode(), notice.errorMessage(),
                        command.resultRef());
                resultCache.put(command.commandId(), completed);
                CompletableFuture<CommandResult> future = pending.remove(command.commandId());
                if (future != null) {
                    future.complete(completed);
                }
                if (command.sourceAgentId() != null) {
                    commandIdsBySourceAgent.computeIfAbsent(command.sourceAgentId(), key -> new ArrayList<>())
                            .add(command.commandId());
                }
                safeAudit(() -> audit.safeAppend("COMMAND_RESULT", AuditDecision.ACCEPTED, null,
                        command.sourceRef(), agentId, null, command.commandId(), command.correlationId(),
                        "WSS", null, null,
                        Map.of("resultId", notice.resultId() == null ? "" : notice.resultId(),
                                "commandCount", transitioned.size())));
            }
            return new CompletionOutcome(updated, commandIdsBySourceAgent);
        });
        // Aggregate results can reference commands from multiple sources; each source only
        // receives the commandIds that belong to it.
        for (Map.Entry<String, List<String>> entry : outcome.sourceNotices().entrySet()) {
            ResultNotice scoped = new ResultNotice(notice.resultId(), entry.getValue(),
                    notice.correlationId(), notice.result(), notice.errorCode(), notice.errorMessage());
            deliverQuietly(entry.getKey(), scoped);
        }
        return outcome.updated();
    }

    /** Marks commands whose deadline passed as UNKNOWN; invoked periodically by the gateway scheduler. */
    public int sweepExpired() {
        Instant now = clock.instant();
        List<AgentCommand> expired = commands.findExpired(now);
        if (expired.isEmpty()) {
            return 0;
        }
        List<String> ids = expired.stream().map(AgentCommand::commandId).toList();
        SweepOutcome outcome = withCommandLocks(ids, () -> {
            List<String> transitionedIds = commands.completeAll(ids, CommandStatus.UNKNOWN, null,
                    NetworkErrorCode.UNKNOWN.wire(), now);
            if (transitionedIds.isEmpty()) {
                return new SweepOutcome(0, Map.of());
            }
            Set<String> transitioned = new LinkedHashSet<>(transitionedIds);
            List<AgentCommand> updated = commands.findByIds(transitionedIds);
            Map<String, List<String>> commandIdsBySourceAgent = new LinkedHashMap<>();
            for (AgentCommand command : updated) {
                if (!transitioned.contains(command.commandId())) {
                    continue;
                }
                CommandResult timedOut = new CommandResult(command.commandId(), command.correlationId(),
                        command.status(), false, Map.of(), command.errorCode(), "deadline exceeded",
                        command.resultRef());
                resultCache.put(command.commandId(), timedOut);
                CompletableFuture<CommandResult> future = pending.remove(command.commandId());
                if (future != null) {
                    future.completeExceptionally(new NetworkException(NetworkErrorCode.UNKNOWN,
                            "command result unknown"));
                }
                if (command.sourceAgentId() != null) {
                    commandIdsBySourceAgent.computeIfAbsent(command.sourceAgentId(), key -> new ArrayList<>())
                            .add(command.commandId());
                }
                safeAudit(() -> audit.safeAppend("COMMAND_TIMEOUT", AuditDecision.REJECTED, "deadline exceeded",
                        command.sourceRef(), command.targetAgentId(), null, command.commandId(),
                        command.correlationId(), "SYSTEM", null, null,
                        Map.of("errorCode", NetworkErrorCode.UNKNOWN.wire())));
            }
            return new SweepOutcome(transitionedIds.size(), commandIdsBySourceAgent);
        });
        for (Map.Entry<String, List<String>> entry : outcome.sourceNotices().entrySet()) {
            ResultNotice notice = new ResultNotice(null, entry.getValue(), null, Map.of(),
                    NetworkErrorCode.UNKNOWN.wire(), "deadline exceeded");
            deliverQuietly(entry.getKey(), notice);
        }
        return outcome.count();
    }

    private void deliverQuietly(String sourceAgentId, ResultNotice notice) {
        try {
            transport.deliverResultToSource(sourceAgentId, notice);
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING, "source result delivery failed for " + sourceAgentId, exception);
        }
    }

    private record CompletionOutcome(List<AgentCommand> updated,
                                     Map<String, List<String>> sourceNotices) {
    }

    private record SweepOutcome(int count, Map<String, List<String>> sourceNotices) {
    }

    public AgentCommand command(String commandId) {
        return commands.findById(commandId)
                .orElseThrow(() -> new NetworkException(NetworkErrorCode.NOT_FOUND, "command not found"));
    }

    public List<AgentCommand> list() {
        return commands.list();
    }

    public static List<String> resolveCommandIds(String commandId, List<String> commandIds) {
        List<String> ids = new ArrayList<>();
        if (commandIds != null) {
            ids.addAll(commandIds);
        }
        if (commandId != null && !commandId.isBlank() && !ids.contains(commandId)) {
            ids.add(commandId);
        }
        return ids;
    }
}
