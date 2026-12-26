package io.github.grandtheory.moss.projectagent.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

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
import io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound;
import io.github.grandtheory.moss.projectagent.gateway.GatewaySender;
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

    /** 记录出站事件的内存 GatewayOutbound；isEstablished 恒 true。 */
    public static final class RecordingOutbound implements GatewayOutbound {
        public final List<Wire> events = new CopyOnWriteArrayList<>();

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
        public boolean isEstablished() {
            return true;
        }

        @Override
        public boolean sendEvent(String eventId, String streamId, long sequence,
                                 String commandId, String correlationId,
                                 Map<String, Object> envelope) {
            events.add(new Wire(eventId, streamId, sequence, commandId, correlationId, envelope));
            return true;
        }
    }

    /** 记录出站帧的内存 GatewaySender；当前连接固定 conn-1/epoch 1（可改）。 */
    public static final class RecordingSender implements GatewaySender {
        public final List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
        public volatile String connectionId = "conn-1";
        public volatile long epoch = 1;
        public volatile boolean sendResult = true;

        @Override
        public boolean sendFrame(Map<String, Object> frame) {
            frames.add(new LinkedHashMap<>(frame));
            return sendResult;
        }

        @Override
        public boolean isCurrent(String candidateConnectionId, long candidateEpoch) {
            return connectionId.equals(candidateConnectionId) && epoch == candidateEpoch;
        }

        @Override
        public String currentConnectionId() {
            return connectionId;
        }

        @Override
        public Long currentEpoch() {
            return epoch;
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
