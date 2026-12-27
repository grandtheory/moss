package io.github.grandtheory.moss.network.harness;

import io.github.grandtheory.moss.network.application.port.AgentEndpointControl;
import io.github.grandtheory.moss.network.application.port.OperationCatalog;
import io.github.grandtheory.moss.network.domain.AgentActions;
import io.github.grandtheory.moss.network.domain.AgentDescriptor;
import io.github.grandtheory.moss.network.domain.AgentError;
import io.github.grandtheory.moss.network.domain.AgentErrorCode;
import io.github.grandtheory.moss.network.domain.AgentEvent;
import io.github.grandtheory.moss.network.domain.AgentEventSnapshot;
import io.github.grandtheory.moss.network.domain.AgentInstance;
import io.github.grandtheory.moss.network.domain.Ack;
import io.github.grandtheory.moss.network.domain.CommandEnvelope;
import io.github.grandtheory.moss.network.domain.CommandOutcome;
import io.github.grandtheory.moss.network.domain.OperationDescriptor;
import io.github.grandtheory.moss.network.domain.OperationVisibility;
import io.github.grandtheory.moss.network.domain.Result;
import io.github.grandtheory.moss.network.domain.SideEffect;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

/** v41 Fake Project Agent：证明网络契约不依赖 DSH；执行业务操作只在 Fake 内部。 */
final class FakeProjectAgentAdapter implements AgentEndpointControl, OperationCatalog {

    private final AgentInstance instance;
    private final Clock clock;
    private final Map<String, OperationDescriptor> operations = new LinkedHashMap<>();
    private final Map<String, Stored> idempotency = new LinkedHashMap<>();
    private final Map<String, List<AgentEvent>> events = new LinkedHashMap<>();
    private final Map<String, Long> streamSequences = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> projects = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> todos = new LinkedHashMap<>();
    private final Map<String, Map<String, Object>> sessions = new LinkedHashMap<>();
    private final AtomicLong inboxSeq = new AtomicLong();
    private final AtomicLong ids = new AtomicLong();

    FakeProjectAgentAdapter(AgentInstance instance, Clock clock) {
        this.instance = instance;
        this.clock = clock;
        operations.put("project.list", op("project.list", "列出项目", SideEffect.READ, "project:read", true));
        operations.put("project.create", op("project.create", "创建项目", SideEffect.WRITE, "project:create", true));
        operations.put("todo.list", op("todo.list", "列出待办", SideEffect.READ, "todo:read", true));
        operations.put("session.create", op("session.create", "创建会话", SideEffect.WRITE, "session:create", true));
        operations.put("session.rename", op("session.rename", "重命名会话", SideEffect.WRITE, "session:control", true));
        operations.put("session.cancel", op("session.cancel", "取消会话", SideEffect.WRITE, "session:control", true));
        operations.put("session.message.append", op("session.message.append", "追加消息", SideEffect.WRITE, "session:message", true));
    }

    private static OperationDescriptor op(
            String name, String description, SideEffect effect, String requiredAction, boolean idempotent) {
        return new OperationDescriptor(name, "v1", description, Map.of(), Map.of(), effect,
                Set.of(requiredAction), idempotent, 15_000, List.of(), List.of(), OperationVisibility.INSPECT);
    }

    @Override
    public AgentDescriptor describe() {
        return instance.descriptor();
    }

    @Override
    public List<OperationDescriptor> help(Set<String> effectiveActions) {
        boolean inspect = AgentActions.allows(effectiveActions, List.of(AgentActions.INSPECT));
        List<OperationDescriptor> visible = new ArrayList<>();
        for (OperationDescriptor op : operations.values()) {
            boolean visibilityOk = op.visibility() == OperationVisibility.PUBLIC || inspect;
            if (visibilityOk && AgentActions.allows(effectiveActions, op.requiredActions())) {
                visible.add(op);
            }
        }
        return List.copyOf(visible);
    }

    @Override
    public CommandOutcome execute(CommandEnvelope command) {
        Instant now = clock.instant();
        OperationDescriptor op = operations.get(command.operation());
        if (op == null) {
            throw new IllegalArgumentException("unsupported operation");
        }
        if (!command.authContext().audience().equals(instance.agentId())
                || !command.authContext().expiresAt().isAfter(now)
                || !AgentActions.allows(command.authContext().scope(), op.requiredActions())
                || !command.authContext().resourceScope().allows(command.resourceScope())
                || !resourceArgsAllowed(command)) {
            throw new IllegalArgumentException("unauthorized command");
        }
        String idempotencyKey = command.authContext().subject() + "|" + command.operation()
                + "|" + command.idempotencyKey();
        Stored prior = idempotency.get(idempotencyKey);
        if (prior != null) {
            Ack ack = new Ack(command.commandId(), true, true, prior.inboxSeq(), now);
            Result result = new Result(command.commandId(), prior.result().status(), true,
                    prior.result().payload(), prior.result().error());
            return new CommandOutcome(ack, result);
        }
        long seq = inboxSeq.incrementAndGet();
        Result result = run(command, now);
        idempotency.put(idempotencyKey, new Stored(seq, result));
        Ack ack = new Ack(command.commandId(), true, false, seq, now);
        return new CommandOutcome(ack, result);
    }

    private Result run(CommandEnvelope command, Instant now) {
        String streamId;
        switch (command.operation()) {
            case "project.list" -> {
                return Result.success(command.commandId(),
                        Map.of("projects", List.copyOf(projects.values())), false);
            }
            case "project.create" -> {
                String projectId = "p_" + ids.incrementAndGet();
                String title = String.valueOf(command.args().getOrDefault("title", "新项目"));
                projects.put(projectId, Map.of("projectId", projectId, "title", title));
                return Result.success(command.commandId(),
                        Map.of("projectId", projectId, "title", title), false);
            }
            case "todo.list" -> {
                return Result.success(command.commandId(),
                        Map.of("todos", List.copyOf(todos.values())), false);
            }
            case "session.create" -> {
                String sessionId = "s_" + ids.incrementAndGet();
                String title = String.valueOf(command.args().getOrDefault("title", "新会话"));
                Map<String, Object> created = new LinkedHashMap<>();
                created.put("sessionId", sessionId);
                created.put("title", title);
                if (command.args().get("projectId") != null) {
                    created.put("projectId", String.valueOf(command.args().get("projectId")));
                }
                sessions.put(sessionId, Map.copyOf(created));
                streamId = sessionId;
                emit(streamId, "session.created", created, now);
                return Result.success(command.commandId(),
                        Map.of("sessionId", sessionId, "title", title, "streamId", sessionId), false);
            }
            case "session.rename" -> {
                String sessionId = requireSession(command, "sessionId");
                String title = requireString(command, "title");
                Map<String, Object> existing = new LinkedHashMap<>(sessions.get(sessionId));
                existing.put("title", title);
                sessions.put(sessionId, Map.copyOf(existing));
                streamId = sessionId;
                emit(streamId, "session.title.changed", Map.of("sessionId", sessionId, "title", title), now);
                return Result.success(command.commandId(), Map.of("sessionId", sessionId, "title", title), false);
            }
            case "session.cancel" -> {
                String sessionId = requireSession(command, "sessionId");
                streamId = sessionId;
                emit(streamId, "session.cancelled", Map.of("sessionId", sessionId), now);
                return Result.success(command.commandId(), Map.of("sessionId", sessionId, "status", "CANCELLED"), false);
            }
            case "session.message.append" -> {
                String sessionId = requireSession(command, "sessionId");
                String text = requireString(command, "message");
                String turnId = "turn_" + ids.incrementAndGet();
                streamId = sessionId;
                emit(streamId, "message.appended",
                        Map.of("sessionId", sessionId, "turnId", turnId, "text", text), now);
                return Result.success(command.commandId(),
                        Map.of("sessionId", sessionId, "turnId", turnId), false);
            }
            default -> {
                return Result.failure(command.commandId(),
                        new AgentError(AgentErrorCode.UNSUPPORTED, "unsupported operation", false, command.correlationId()),
                        false);
            }
        }
    }

    private static String requireString(CommandEnvelope command, String key) {
        Object value = command.args().get(key);
        if (value == null || String.valueOf(value).isBlank()) {
            throw new IllegalArgumentException(key + " 不能为空");
        }
        return String.valueOf(value);
    }

    private String requireSession(CommandEnvelope command, String key) {
        String sessionId = requireString(command, key);
        if (!sessions.containsKey(sessionId)) {
            throw new IllegalArgumentException("session not found");
        }
        return sessionId;
    }

    private static boolean resourceArgsAllowed(CommandEnvelope command) {
        for (Map.Entry<String, Set<String>> entry : command.authContext().resourceScope().constraints().entrySet()) {
            Object value = command.args().get(entry.getKey());
            if (value != null && !entry.getValue().contains(String.valueOf(value))) {
                return false;
            }
        }
        return true;
    }

    private void emit(String streamId, String type, Map<String, Object> payload, Instant now) {
        long sequence = streamSequences.merge(streamId, 1L, Long::sum);
        AgentEvent event = new AgentEvent(
                "evt-" + UUID.randomUUID(),
                streamId,
                sequence,
                type,
                instance.agentId(),
                now,
                payload);
        events.computeIfAbsent(streamId, ignored -> new ArrayList<>()).add(event);
    }

    @Override
    public List<AgentEvent> events(String streamId, long sinceSeq) {
        return events.getOrDefault(streamId, List.of()).stream()
                .filter(event -> event.sequence() > sinceSeq)
                .toList();
    }

    @Override
    public AgentEventSnapshot snapshot(String streamId, long sinceSeq) {
        return new AgentEventSnapshot(streamSequences.getOrDefault(streamId, 0L), events(streamId, sinceSeq));
    }

    @Override
    public List<OperationDescriptor> operations() {
        return List.copyOf(operations.values());
    }

    @Override
    public java.util.Optional<OperationDescriptor> find(String operation) {
        return java.util.Optional.ofNullable(operations.get(operation));
    }

    private record Stored(long inboxSeq, Result result) {
    }
}
