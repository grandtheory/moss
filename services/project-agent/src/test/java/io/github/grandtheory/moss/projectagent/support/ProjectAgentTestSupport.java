package io.github.grandtheory.moss.projectagent.support;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import cn.grandtheory.lattice.sdk.node.CommandDecision;
import cn.grandtheory.lattice.sdk.node.CommandReply;
import cn.grandtheory.lattice.sdk.node.NodeCommandRequest;
import cn.grandtheory.lattice.sdk.node.StreamEvent;

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.Usage;
import io.github.grandtheory.moss.domain.AttentionPolicy;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.MossConfig;
import io.github.grandtheory.moss.harness.ToolGuardSettings;
import io.github.grandtheory.moss.harness.UuidIdGenerator;
import io.github.grandtheory.moss.projectagent.api.CommandContext;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.OperationOutcome;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.ops.ProjectAgentOperations;
import io.github.grandtheory.moss.projectagent.turns.MossTurnExecutor;
import io.github.grandtheory.moss.projectagent.turns.ProjectAgentFakeDshMain;
import io.github.grandtheory.moss.projectagent.turns.SessionTurnRunner;
import io.github.grandtheory.moss.projectagent.turns.TurnExecutor;

/** Project Agent 测试夹具：内存 MossAssembly + 可选真实假 DSH / 可控 TurnExecutor。 */
public final class ProjectAgentTestSupport {

    private ProjectAgentTestSupport() {
    }

    public static Fixture open(Path storage, String scenario, TurnExecutor executor)
            throws IOException {
        return open(storage, scenario, executor, null);
    }

    public static Fixture open(Path storage, String scenario, TurnExecutor executor,
                               io.github.grandtheory.moss.adapter.postgres.PostgresSettings database)
            throws IOException {
        Files.createDirectories(storage);
        Path dshBase = storage.resolve("dsh-base");
        Files.createDirectories(dshBase);
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(), "-cp", System.getProperty("java.class.path"),
                ProjectAgentFakeDshMain.class.getName(), scenario);
        DshSettings dsh = new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                dshBase, "XIAOMI_API_KEY",
                Duration.ofSeconds(5), Duration.ofSeconds(2), command);
        MossConfig config = new MossConfig(
                "t_default", "Default", "cli", "alice", null,
                storage, false, dsh, database,
                Duration.ofMinutes(1), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1),
                ToolGuardSettings.disabled(), Map.of());
        MossAssembly assembly = MossAssembly.open(config);
        assembly.server().start();
        var context = assembly.server().resolve("t_default", "cli", "alice", "Project Agent");
        RuntimeLocation location = assembly.provisionWorkspace(context);
        Principal principal = context.principal();
        SessionScope scope = new SessionScope(
                context.tenant().tenantId(), principal.principalId(),
                context.workspace().workspaceId(), context.agent().agentId());
        InstanceIdentity identity = new InstanceIdentity(
                context.tenant().tenantId(), principal.principalId(),
                context.workspace().workspaceId(), context.agent().agentId());
        assembly.attentionPolicyService().register(principal, "moss.project-agent",
                List.of(new AttentionPolicy("moss.project-agent", "TODO", true, null, null)));
        Clock clock = Clock.system();
        UuidIdGenerator ids = new UuidIdGenerator();
        if (assembly.sessionService().findMain(scope.tenantId(), scope.principalId()).isEmpty()) {
            assembly.sessionService().adoptRoot(scope, ids.next("s_"), clock.now());
        }
        RecordingOutbound outbound = new RecordingOutbound();
        EventProjector projector = new EventProjector(assembly.attentionService(), principal);
        EventPublisher publisher = new EventPublisher(
                assembly.workbenchEventService(), projector,
                sessionId -> assembly.sessionService().find(sessionId)
                        .filter(session -> session.scope().equals(scope)).isPresent());
        publisher.bind(outbound);
        assembly.attentionService().setEventListener(publisher::onEvent);
        EventRecorder recorder = new EventRecorder(
                assembly.workbenchEventService(), publisher, clock, ids, identity);
        TurnExecutor actualExecutor = executor == null
                ? new MossTurnExecutor(assembly.server()) : executor;
        SessionTurnRunner turns = new SessionTurnRunner(
                actualExecutor, assembly.sessionService(), assembly.taskService(),
                assembly.workbenchEventService(), recorder, identity,
                location.workspaceRoot());
        ProjectAgentOperations operations = new ProjectAgentOperations(
                identity, principal, context.workspace(), assembly.taskService(),
                assembly.sessionService(), assembly.attentionService(),
                assembly.workbenchEventService(), turns, recorder, ids, clock,
                () -> assembly.server().requireLiveIdentity(context));
        return new Fixture(storage, location, scope, identity, principal, context,
                assembly, publisher, outbound, recorder, turns, operations,
                assembly.taskService(), assembly.sessionService(),
                assembly.attentionService(), assembly.workbenchEventService());
    }

    public static final class Fixture implements AutoCloseable {
        public final Path storage;
        public final RuntimeLocation location;
        public final SessionScope scope;
        public final InstanceIdentity identity;
        public final Principal principal;
        public final io.github.grandtheory.moss.application.PrincipalContext context;
        public final MossAssembly assembly;
        public final EventPublisher publisher;
        public final RecordingOutbound outbound;
        public final EventRecorder recorder;
        public final SessionTurnRunner turns;
        public final ProjectAgentOperations operations;
        public final TaskService tasks;
        public final SessionService sessions;
        public final AttentionService attention;
        public final WorkbenchEventService events;

        Fixture(Path storage, RuntimeLocation location, SessionScope scope,
                InstanceIdentity identity, Principal principal,
                io.github.grandtheory.moss.application.PrincipalContext context,
                MossAssembly assembly, EventPublisher publisher,
                RecordingOutbound outbound, EventRecorder recorder,
                SessionTurnRunner turns, ProjectAgentOperations operations,
                TaskService tasks, SessionService sessions, AttentionService attention,
                WorkbenchEventService events) {
            this.storage = storage;
            this.location = location;
            this.scope = scope;
            this.identity = identity;
            this.principal = principal;
            this.context = context;
            this.assembly = assembly;
            this.publisher = publisher;
            this.outbound = outbound;
            this.recorder = recorder;
            this.turns = turns;
            this.operations = operations;
            this.tasks = tasks;
            this.sessions = sessions;
            this.attention = attention;
            this.events = events;
        }

        public OperationOutcome invoke(String operation, Map<String, Object> args) {
            return invoke(operation, args, null, "corr-1");
        }

        public OperationOutcome invoke(String operation, Map<String, Object> args,
                                       String sourceRef, String correlationId) {
            OperationOutcome outcome = operations.invoke(operation, args, new CommandContext(
                    sourceRef, "cmd-" + System.nanoTime(), correlationId, null));
            if (outcome.afterResult() != null) {
                outcome.afterResult().run();
            }
            return outcome;
        }

        public void release() throws IOException {
            Files.writeString(location.workspaceRoot().resolve("release-turn"), "go");
        }

        @Override
        public void close() {
            try {
                assembly.close();
            } catch (RuntimeException ignored) {
                // test cleanup
            }
        }
    }

    /** 记录经 EventPublisher.EventSink 发布出的事件；可配置拒绝发布模拟 SDK 拒绝。 */
    public static final class RecordingOutbound implements EventPublisher.EventSink {
        public final List<Wire> events = new CopyOnWriteArrayList<>();
        public volatile boolean rejectPublish;

        public record Wire(String eventId, String streamId, long sequence,
                           String commandId, String correlationId,
                           Map<String, Object> envelope) {
            public String type() {
                return (String) envelope.get("type");
            }

            public Map<String, Object> payload() {
                @SuppressWarnings("unchecked")
                Map<String, Object> inner = (Map<String, Object>) envelope.get("payload");
                return inner;
            }
        }

        @Override
        public void publish(StreamEvent event) {
            if (rejectPublish) {
                throw new IllegalStateException("publish rejected");
            }
            events.add(new Wire(event.eventId(), event.streamId(), event.sequence(),
                    event.commandId(), event.correlationId(), event.payload()));
        }
    }

    /**
     * 测试侧模拟 LatticeNode 命令入站路径：复刻 SDK 1.2 字段校验/连接代际检查，
     * 调用真实 CommandDispatcher 的 beforeAck/handle，记录 ack/result/error 帧并运行 afterResult。
     */
    public static final class RecordingSender implements AutoCloseable {
        public final List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
        public volatile String connectionId = "conn-1";
        public volatile long epoch = 1;
        private final ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        private volatile CommandDispatcher dispatcher;

        public CommandDispatcher dispatcher(SourceRefPolicy policy,
                                            ProjectAgentOperations operations,
                                            io.github.grandtheory.moss.application.port.Clock clock) {
            CommandDispatcher created = new CommandDispatcher(policy, operations, clock);
            this.dispatcher = created;
            return created;
        }

        private void record(Map<String, Object> frame) {
            frames.add(new LinkedHashMap<>(frame));
        }

        private void sendError(String code, String message, String correlationId,
                               String commandId) {
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("v", 1);
            error.put("type", "error");
            error.put("code", code);
            error.put("message", message);
            error.put("retryable", "E_UNAVAILABLE".equals(code) || "E_UNKNOWN".equals(code));
            if (correlationId != null) {
                error.put("correlationId", correlationId);
            }
            if (commandId != null) {
                error.put("commandId", commandId);
            }
            record(error);
        }

        public void handleCommand(Map<String, Object> frame) {
            String correlationRaw = rawString(frame, "correlationId");
            String correlationId = correlationRaw == null || correlationRaw.isBlank()
                    ? null : correlationRaw;
            String commandRaw = rawString(frame, "commandId");
            String echoCorrelation = echoableId(correlationRaw);
            String echoCommand = echoableId(commandRaw);
            Object rawConnection = frame.get("connectionId");
            Object rawEpoch = frame.get("epoch");
            boolean validConnection = rawConnection instanceof String text && !text.isBlank();
            Long parsedEpoch = rawEpoch instanceof Number number ? integralLong(number) : null;
            boolean validEpoch = parsedEpoch != null && parsedEpoch >= 1;
            if (!validConnection || !validEpoch) {
                sendError("E_VALIDATION", "command requires connectionId and epoch",
                        echoCorrelation, echoCommand);
                return;
            }
            if (!matchesCurrent(frame)) {
                sendError("E_CONFLICT", "command connectionId/epoch is not current",
                        echoCorrelation, echoCommand);
                return;
            }
            if (commandRaw == null || commandRaw.isBlank()) {
                sendError("E_VALIDATION", "command requires commandId", echoCorrelation, null);
                return;
            }
            if (commandRaw.length() > 256
                    || (correlationRaw != null && correlationRaw.length() > 256)) {
                sendError("E_VALIDATION", "commandId/correlationId 长度不能超过 256",
                        echoCorrelation, echoCommand);
                return;
            }
            String operation = rawOptionalText(frame, "operation");
            if (operation == null) {
                sendError("E_VALIDATION", "command requires operation",
                        correlationId, commandRaw);
                return;
            }
            Map<String, Object> args;
            Map<String, Object> headers;
            try {
                args = requiredMap(frame, "args");
                headers = mapValue(frame, "headers");
            } catch (IllegalArgumentException invalid) {
                sendError("E_VALIDATION", invalid.getMessage(), correlationId, commandRaw);
                return;
            }
            Instant deadlineAt;
            try {
                deadlineAt = rawInstantValue(frame, "deadlineAt");
            } catch (IllegalArgumentException invalid) {
                sendError("E_VALIDATION", invalid.getMessage(), correlationId, commandRaw);
                return;
            }
            NodeCommandRequest request = new NodeCommandRequest(
                    commandRaw, correlationId, rawOptionalText(frame, "idempotencyKey"),
                    rawString(frame, "sourceRef"), rawOptionalText(frame, "sourceAgentId"),
                    rawOptionalText(frame, "targetAgentId"), operation, args, headers,
                    deadlineAt);
            CommandDispatcher current = dispatcher;
            if (current == null) {
                sendAck(request.commandId());
                workers.execute(() -> sendResult(request, CommandReply.failure(
                        "E_UNSUPPORTED", "no command handler configured")));
                return;
            }
            CommandDecision decision;
            try {
                decision = current.beforeAck(request);
            } catch (RuntimeException failure) {
                decision = null;
            }
            if (decision == null) {
                sendAck(request.commandId());
                workers.execute(() -> sendResult(request, CommandReply.failure(
                        "E_INTERNAL", "command handler failed")));
                return;
            }
            switch (decision.action()) {
                case ACK_ONLY -> sendAck(request.commandId());
                case RESULT_ONLY -> {
                    CommandReply reply = decision.reply();
                    if (reply == null) {
                        reply = CommandReply.failure("E_INTERNAL",
                                "command decision returned null reply");
                    }
                    sendResult(request, reply);
                }
                case ACK_AND_HANDLE -> {
                    sendAck(request.commandId());
                    workers.execute(() -> {
                        CommandReply reply;
                        try {
                            reply = current.handle(request);
                            if (reply == null) {
                                reply = CommandReply.failure("E_INTERNAL",
                                        "command handler returned null");
                            }
                        } catch (RuntimeException failure) {
                            reply = CommandReply.failure("E_INTERNAL",
                                    "command handler failed");
                        }
                        sendResult(request, reply);
                    });
                }
            }
        }

        private void sendAck(String commandId) {
            Map<String, Object> ack = new LinkedHashMap<>();
            ack.put("v", 1);
            ack.put("type", "ack");
            ack.put("commandId", commandId);
            ack.put("accepted", true);
            ack.put("connectionId", connectionId);
            ack.put("epoch", epoch);
            record(ack);
        }

        private void sendResult(NodeCommandRequest request, CommandReply reply) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("v", 1);
            result.put("type", "result");
            result.put("commandId", request.commandId());
            if (request.correlationId() != null) {
                result.put("correlationId", request.correlationId());
            }
            result.put("connectionId", connectionId);
            result.put("epoch", epoch);
            result.put("result", reply.result());
            if (reply.failed()) {
                result.put("error", reply.error());
            }
            record(result);
            Runnable afterResult = reply.afterResult();
            if (afterResult != null) {
                try {
                    afterResult.run();
                } catch (RuntimeException ignored) {
                    // SDK logs and continues
                }
            }
        }

        private boolean matchesCurrent(Map<String, Object> frame) {
            Object frameConnection = frame.get("connectionId");
            Long parsed = frame.get("epoch") instanceof Number number
                    ? integralLong(number) : null;
            return frameConnection instanceof String text && text.equals(connectionId)
                    && parsed != null && parsed == epoch;
        }

        private static Long integralLong(Number number) {
            if (number instanceof Byte || number instanceof Short
                    || number instanceof Integer || number instanceof Long) {
                return number.longValue();
            }
            try {
                return new BigDecimal(number.toString()).longValueExact();
            } catch (NumberFormatException | ArithmeticException invalid) {
                return null;
            }
        }

        private static String rawString(Map<String, Object> frame, String key) {
            Object value = frame.get(key);
            return value instanceof String string ? string : null;
        }

        private static String rawOptionalText(Map<String, Object> frame, String key) {
            String value = rawString(frame, key);
            return value == null || value.isBlank() ? null : value;
        }

        private static String echoableId(String value) {
            return value == null || value.isBlank() || value.length() > 256 ? null : value;
        }

        private static Map<String, Object> requiredMap(Map<String, Object> frame, String key) {
            Object value = frame.get(key);
            if (!(value instanceof Map<?, ?> map)) {
                throw new IllegalArgumentException(key + " must be a JSON object");
            }
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                copy.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return copy;
        }

        private static Map<String, Object> mapValue(Map<String, Object> frame, String key) {
            if (!frame.containsKey(key) || frame.get(key) == null) {
                return Map.of();
            }
            return requiredMap(frame, key);
        }

        private static Instant rawInstantValue(Map<String, Object> frame, String key) {
            Object raw = frame.get(key);
            if (raw == null) {
                return null;
            }
            if (!(raw instanceof String value) || value.isBlank()) {
                throw new IllegalArgumentException(key + " must be an ISO-8601 instant");
            }
            try {
                return Instant.parse(value);
            } catch (RuntimeException invalid) {
                throw new IllegalArgumentException(key + " must be an ISO-8601 instant");
            }
        }

        @Override
        public void close() {
            workers.shutdownNow();
        }

        public List<Map<String, Object>> frames(String type) {
            return frames.stream().filter(frame -> type.equals(frame.get("type"))).toList();
        }

        public Map<String, Object> awaitFrame(String type, int index, long timeoutMs)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                List<Map<String, Object>> matching = frames(type);
                if (matching.size() > index) {
                    return matching.get(index);
                }
                Thread.sleep(10);
            }
            throw new AssertionError("timed out waiting for frame " + type + "#" + index
                    + "; got=" + frames);
        }

        public Map<String, Object> awaitResult(String commandId, long timeoutMs)
                throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                for (Map<String, Object> frame : frames("result")) {
                    if (commandId.equals(frame.get("commandId"))) {
                        return frame;
                    }
                }
                Thread.sleep(10);
            }
            throw new AssertionError("timed out waiting for result " + commandId + "; got=" + frames);
        }
    }

    /** 可控 TurnExecutor：默认立即完成；可配置阻塞/事件/停止结果。 */
    public static final class ControllableTurnExecutor implements TurnExecutor {
        public final List<Call> calls = new CopyOnWriteArrayList<>();
        public volatile boolean autoComplete = true;
        public volatile List<TurnEvent> autoEvents = List.of();
        public volatile TurnResult autoResult =
                new TurnResult(TurnResult.Status.FINISHED, "ok", null, Usage.EMPTY);
        public volatile boolean stopResult = true;
        public volatile boolean failOnSubmit = false;
        public volatile boolean acceptBeforeBlock = true;
        public volatile boolean block = false;

        public static final class Call {
            public final String sessionId;
            public final String text;
            public final Consumer<TurnEvent> events;
            public final CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            public final CompletableFuture<Void> accepted = new CompletableFuture<>();
            private final Runnable onAccepted;
            volatile boolean stopped;

            Call(String sessionId, String text, Consumer<TurnEvent> events,
                 Runnable onAccepted) {
                this.sessionId = sessionId;
                this.text = text;
                this.events = events;
                this.onAccepted = onAccepted;
            }

            public void accept() {
                onAccepted.run();
                accepted.complete(null);
            }

            public void emit(String type, String json) {
                events.accept(new TurnEvent(type, json));
            }

            public void complete(TurnResult result) {
                finished.complete(result);
            }

            public void complete(String text) {
                complete(new TurnResult(TurnResult.Status.FINISHED, text, null,
                        new Usage(3, 5)));
            }
        }

        @Override
        public TurnResult submit(String tenantId, String principalId, String sessionId,
                                 String text, Consumer<TurnEvent> events, Runnable onAccepted) {
            if (failOnSubmit) {
                throw new IllegalStateException("runtime start failed");
            }
            Call call = new Call(sessionId, text, events, onAccepted);
            calls.add(call);
            if (acceptBeforeBlock) {
                call.accept();
            }
            if (autoComplete) {
                for (TurnEvent event : autoEvents) {
                    call.emit(event.type(), event.json());
                }
                call.complete(autoResult);
            }
            try {
                return call.finished.get(30, TimeUnit.SECONDS);
            } catch (Exception failure) {
                throw new IllegalStateException("fake turn failed", failure);
            }
        }

        @Override
        public boolean stop(String sessionId) {
            if (!stopResult) {
                return false;
            }
            for (Call call : calls) {
                if (call.sessionId.equals(sessionId) && !call.finished.isDone()) {
                    call.stopped = true;
                    call.complete(new TurnResult(TurnResult.Status.STOPPED,
                            "", "turn stopped by request", Usage.EMPTY));
                    return true;
                }
            }
            return false;
        }

        public Call awaitCall(int index, long timeoutMs) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
            while (System.nanoTime() < deadline) {
                if (calls.size() > index) {
                    return calls.get(index);
                }
                Thread.sleep(10);
            }
            throw new AssertionError("timed out waiting for turn call " + index);
        }
    }

    public static List<Map<String, Object>> eventsOfType(RecordingOutbound outbound,
                                                         String streamId, String type) {
        List<Map<String, Object>> result = new ArrayList<>();
        for (RecordingOutbound.Wire wire : outbound.events) {
            if (type.equals(wire.type())
                    && (streamId == null || streamId.equals(wire.streamId()))) {
                result.add(wire.payload());
            }
        }
        return result;
    }

    public static void awaitCondition(java.util.function.BooleanSupplier condition,
                                      long timeoutMs, String message) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out: " + message);
    }
}
