package io.github.grandtheory.moss.network.service.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.grandtheory.moss.network.service.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.service.application.port.AgentTransport;
import io.github.grandtheory.moss.network.service.application.port.AuditStore;
import io.github.grandtheory.moss.network.service.application.port.CommandStore;
import io.github.grandtheory.moss.network.service.domain.AgentCommand;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AuditRecord;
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
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class CommandServiceTest {
    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private final InMemoryDirectory directory = new InMemoryDirectory();
    private final InMemoryCommandStore store = new InMemoryCommandStore();
    private final RecordingTransport transport = new RecordingTransport();
    private final InMemoryAuditStore auditStore = new InMemoryAuditStore();
    private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);
    private CommandService service;

    @BeforeEach
    void setUp() {
        directory.register(new AgentInstance("agent-b", null, null, "B", "v1", "v1",
                Map.of(), true, NOW, NOW, null, Map.of()));
        directory.register(new AgentInstance("agent-a", null, null, "A", "v1", "v1",
                Map.of(), true, NOW, NOW, null, Map.of()));
        directory.register(new AgentInstance("agent-c", null, null, "C", "v1", "v1",
                Map.of(), true, NOW, NOW, null, Map.of()));
        transport.online.add("agent-b");
        AuditService audit = new AuditService(auditStore, clock);
        service = new CommandService(directory, store, transport, audit, clock, Duration.ofSeconds(5));
    }

    @Test
    void routesCommandAndCompletesOnResult() {
        CommandResult accepted = service.submitAsync(new CommandRequest("agent-b", "op.create",
                Map.of("x", 1), Map.of("token", "opaque"), "idem-1", "corr-1", null),
                "caller-a", null, "HTTP");
        AgentCommand routed = store.findById(accepted.commandId()).orElseThrow();
        assertThat(routed.status()).isEqualTo(CommandStatus.ROUTED);
        assertThat(routed.correlationId()).isEqualTo("corr-1");
        assertThat(routed.idempotencyKey()).isEqualTo("idem-1");
        assertThat(transport.sent).hasSize(1);
        assertThat(transport.sent.get(0).headers()).containsEntry("token", "opaque");

        service.onAck("agent-b", routed.connectionId(), routed.epoch(), routed.commandId());
        assertThat(store.findById(routed.commandId()).orElseThrow().status()).isEqualTo(CommandStatus.ACKED);
        service.onResult("agent-b", routed.connectionId(), routed.epoch(),
                new ResultNotice("res-1", List.of(routed.commandId()), "corr-1", Map.of("ok", true), null));
        AgentCommand done = store.findById(routed.commandId()).orElseThrow();
        assertThat(done.status()).isEqualTo(CommandStatus.SUCCEEDED);
        assertThat(done.resultRef()).isEqualTo("res-1");
    }

    @Test
    void idempotencyReturnsDuplicateAndDoesNotSendAgain() {
        CommandRequest request = new CommandRequest("agent-b", "op.create", Map.of("x", 1), Map.of(),
                "idem-1", null, null);
        CommandResult first = service.submitAsync(request, "caller-a", null, "HTTP");
        CommandResult second = service.submitAsync(request, "caller-a", null, "HTTP");
        assertThat(second.commandId()).isEqualTo(first.commandId());
        assertThat(second.duplicate()).isTrue();
        assertThat(transport.sent).hasSize(1);
    }

    @Test
    void rejectsReusedIdempotencyKeyWithDifferentRequest() {
        service.submitAsync(new CommandRequest("agent-b", "op.create", Map.of("x", 1), Map.of(),
                "idem-1", null, null), "caller-a", null, "HTTP");
        assertThatThrownBy(() -> service.submitAsync(new CommandRequest("agent-b", "op.create",
                Map.of("x", 2), Map.of(), "idem-1", null, null), "caller-a", null, "HTTP"))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.CONFLICT);
    }

    @Test
    void aggregateResultUpdatesAllReferencedCommandsAtomically() {
        CommandResult first = service.submitAsync(new CommandRequest("agent-b", "op.append",
                Map.of("x", 1), Map.of(), "idem-1", "corr-1", null), "caller-a", null, "HTTP");
        CommandResult second = service.submitAsync(new CommandRequest("agent-b", "op.append",
                Map.of("x", 2), Map.of(), "idem-2", "corr-1", null), "caller-a", null, "HTTP");
        AgentCommand c1 = store.findById(first.commandId()).orElseThrow();
        AgentCommand c2 = store.findById(second.commandId()).orElseThrow();
        service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-agg",
                List.of(c1.commandId(), c2.commandId()), "corr-1", Map.of("merged", true), null));
        AgentCommand u1 = store.findById(c1.commandId()).orElseThrow();
        AgentCommand u2 = store.findById(c2.commandId()).orElseThrow();
        assertThat(u1.status()).isEqualTo(CommandStatus.SUCCEEDED);
        assertThat(u2.status()).isEqualTo(CommandStatus.SUCCEEDED);
        assertThat(u1.resultRef()).isEqualTo("res-agg");
        assertThat(u2.resultRef()).isEqualTo("res-agg");
    }

    @Test
    void terminalCommandIsNotOverwrittenByLaterResult() {
        CommandResult accepted = service.submitAsync(new CommandRequest("agent-b", "op.create",
                Map.of(), Map.of(), null, null, null), "caller-a", null, "HTTP");
        AgentCommand c = store.findById(accepted.commandId()).orElseThrow();
        service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-1", List.of(c.commandId()),
                null, Map.of(), null));
        service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-2", List.of(c.commandId()),
                null, Map.of(), "E_REJECTED"));
        AgentCommand after = store.findById(c.commandId()).orElseThrow();
        assertThat(after.status()).isEqualTo(CommandStatus.SUCCEEDED);
        assertThat(after.resultRef()).isEqualTo("res-1");
        assertThat(after.errorCode()).isNull();
    }

    @Test
    void sourceAgentOnlyReceivesItsOwnCommandIdsInAggregateResult() {
        CommandResult fromA = service.submitAsync(new CommandRequest("agent-b", "op.append", Map.of(),
                Map.of(), "idem-a", "corr-1", null), "executor-a", "agent-a", "WSS");
        CommandResult fromC = service.submitAsync(new CommandRequest("agent-b", "op.append", Map.of(),
                Map.of(), "idem-c", "corr-1", null), "executor-c", "agent-c", "WSS");
        service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-1",
                List.of(fromA.commandId(), fromC.commandId()), "corr-1", Map.of("ok", true), null));
        assertThat(transport.sourceResults).hasSize(2);
        assertThat(transport.sourceResults).anySatisfy(entry -> {
            assertThat(entry.getKey()).isEqualTo("agent-a");
            assertThat(entry.getValue().commandIds()).containsExactly(fromA.commandId());
        });
        assertThat(transport.sourceResults).anySatisfy(entry -> {
            assertThat(entry.getKey()).isEqualTo("agent-c");
            assertThat(entry.getValue().commandIds()).containsExactly(fromC.commandId());
        });
    }

    @Test
    void offlineTargetIsUnavailableAndNoCommandIsSaved() {
        transport.online.remove("agent-b");
        assertThatThrownBy(() -> service.submitAsync(new CommandRequest("agent-b", "op", Map.of(), Map.of(),
                null, null, null), "caller-a", null, "HTTP"))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.UNAVAILABLE);
        assertThat(store.list()).isEmpty();
    }

    @Test
    void waitTimeoutMarksCommandUnknown() {
        assertThatThrownBy(() -> service.submitAndWait(new CommandRequest("agent-b", "op", Map.of(), Map.of(),
                null, null, NOW.plusSeconds(1)), "caller-a", null, "HTTP", Duration.ofMillis(20)))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.UNKNOWN);
        assertThat(store.list()).hasSize(1);
        assertThat(store.list().get(0).status()).isEqualTo(CommandStatus.UNKNOWN);
    }

    @Test
    void commandTerminalBeforeRoutingIsNotDispatched() {
        store.rejectRoutedUpdate = true;
        CommandService custom = new CommandService(directory, store, transport,
                new AuditService(auditStore, clock), clock, Duration.ofSeconds(5));
        assertThatThrownBy(() -> custom.submitAndWait(new CommandRequest("agent-b", "op", Map.of(), Map.of(),
                null, null, NOW.plusSeconds(1)), "caller-a", null, "HTTP", Duration.ofSeconds(1)))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.UNKNOWN);
        assertThat(transport.sent).isEmpty();
        assertThat(store.list()).singleElement()
                .extracting(AgentCommand::status).isEqualTo(CommandStatus.UNKNOWN);
    }


    @Test
    void aggregateResultWithInvalidReferenceIsRejectedWithoutPartialUpdate() {
        CommandResult first = service.submitAsync(new CommandRequest("agent-b", "op.append",
                Map.of("x", 1), Map.of(), "idem-1", "corr-1", null), "caller-a", null, "HTTP");
        CommandResult second = service.submitAsync(new CommandRequest("agent-b", "op.append",
                Map.of("x", 2), Map.of(), "idem-2", "corr-1", null), "caller-a", null, "HTTP");
        AgentCommand c1 = store.findById(first.commandId()).orElseThrow();
        AgentCommand c2 = store.findById(second.commandId()).orElseThrow();
        store.update(c2.routed("conn-other", 9, NOW));
        assertThatThrownBy(() -> service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-bad",
                List.of(c1.commandId(), c2.commandId()), "corr-1", Map.of(), null)))
                .isInstanceOf(NetworkException.class)
                .extracting(ex -> ((NetworkException) ex).code())
                .isEqualTo(NetworkErrorCode.CONFLICT);
        assertThat(store.findById(c1.commandId()).orElseThrow().status()).isEqualTo(CommandStatus.ROUTED);
        assertThat(store.findById(c2.commandId()).orElseThrow().status()).isEqualTo(CommandStatus.ROUTED);
    }

    @Test
    void duplicateLateResultDoesNotOverwriteCacheOrNotifySourceAgain() {
        CommandResult accepted = service.submitAsync(new CommandRequest("agent-b", "op.create",
                Map.of(), Map.of(), "idem-1", null, null), "executor-a", "agent-a", "WSS");
        AgentCommand c = store.findById(accepted.commandId()).orElseThrow();
        service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-1", List.of(c.commandId()),
                null, Map.of("ok", true), null));
        assertThat(transport.sourceResults).hasSize(1);
        service.onResult("agent-b", "conn-1", 1, new ResultNotice("res-2", List.of(c.commandId()),
                null, Map.of("ok", false), "E_REJECTED", "denied"));
        assertThat(transport.sourceResults).hasSize(1);
        CommandResult duplicate = service.submitAsync(new CommandRequest("agent-b", "op.create",
                Map.of(), Map.of(), "idem-1", null, null), "executor-a", "agent-a", "WSS");
        assertThat(duplicate.duplicate()).isTrue();
        assertThat(duplicate.result()).containsEntry("ok", true);
        assertThat(store.findById(c.commandId()).orElseThrow().resultRef()).isEqualTo("res-1");
    }

    @Test
    void sweepExpiredMarksAsyncCommandUnknownAndNotifiesSource() {
        CommandResult accepted = service.submitAsync(new CommandRequest("agent-b", "op.create",
                Map.of(), Map.of(), "idem-1", null, NOW.plusSeconds(1)), "executor-a", "agent-a", "WSS");
        CommandService later = new CommandService(directory, store, transport,
                new AuditService(auditStore, Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC)),
                Clock.fixed(NOW.plusSeconds(2), ZoneOffset.UTC), Duration.ofSeconds(5));
        assertThat(later.sweepExpired()).isEqualTo(1);
        AgentCommand expired = store.findById(accepted.commandId()).orElseThrow();
        assertThat(expired.status()).isEqualTo(CommandStatus.UNKNOWN);
        assertThat(expired.errorCode()).isEqualTo("E_UNKNOWN");
        assertThat(transport.sourceResults).anySatisfy(entry -> {
            assertThat(entry.getKey()).isEqualTo("agent-a");
            assertThat(entry.getValue().errorCode()).isEqualTo("E_UNKNOWN");
        });
    }

    @Test
    void opaqueMapsAcceptJsonNullValues() {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("x", null);
        CommandRequest request = new CommandRequest("agent-b", "op", args, args, null, null, null);
        assertThat(request.args()).containsKey("x");
        assertThat(request.args().get("x")).isNull();
        CommandResult result = service.submitAsync(request, "caller-a", null, "HTTP");
        assertThat(result.status()).isEqualTo(CommandStatus.ACCEPTED);
    }

    static final class InMemoryDirectory implements AgentDirectory {
        private final Map<String, AgentInstance> instances = new LinkedHashMap<>();

        @Override
        public void register(AgentInstance instance) {
            instances.put(instance.agentId(), instance);
        }

        @Override
        public void update(AgentInstance instance) {
            instances.put(instance.agentId(), instance);
        }

        @Override
        public void revoke(String agentId, Instant revokedAt) {
            AgentInstance current = instances.get(agentId);
            if (current != null) {
                instances.put(agentId, current.revoked(revokedAt));
            }
        }

        @Override
        public void updateHello(String agentId, String agentType, String runtimeRef, String displayName,
                                String description, String instructions,
                                String protocolVersion, String catalogVersion,
                                Map<String, Object> capabilitySummary, Map<String, Object> metadata,
                                Instant updatedAt) {
            AgentInstance current = instances.get(agentId);
            if (current != null) {
                instances.put(agentId, new AgentInstance(agentId,
                        agentType == null ? current.agentType() : agentType,
                        runtimeRef == null ? current.runtimeRef() : runtimeRef,
                        displayName == null ? current.displayName() : displayName,
                        description == null ? current.description() : description,
                        instructions == null ? current.instructions() : instructions,
                        protocolVersion == null ? current.protocolVersion() : protocolVersion,
                        catalogVersion == null ? current.catalogVersion() : catalogVersion,
                        capabilitySummary == null ? current.capabilitySummary() : capabilitySummary,
                        current.listed(), current.registeredAt(), updatedAt, current.revokedAt(),
                        metadata == null ? current.metadata() : metadata));
            }
        }

        @Override
        public void setListed(String agentId, boolean listed, Instant updatedAt) {
            AgentInstance current = instances.get(agentId);
            if (current != null) {
                instances.put(agentId, new AgentInstance(agentId, current.agentType(), current.runtimeRef(),
                        current.displayName(), current.protocolVersion(), current.catalogVersion(),
                        current.capabilitySummary(), listed, current.registeredAt(), updatedAt,
                        current.revokedAt(), current.metadata()));
            }
        }

        @Override
        public Optional<AgentInstance> find(String agentId) {
            return Optional.ofNullable(instances.get(agentId));
        }

        @Override
        public List<AgentInstance> list() {
            return new ArrayList<>(instances.values());
        }
    }

    static final class InMemoryCommandStore implements CommandStore {
        private final Map<String, AgentCommand> commands = new LinkedHashMap<>();
        boolean rejectRoutedUpdate;

        @Override
        public void save(AgentCommand command) {
            commands.put(command.commandId(), command);
        }

        @Override
        public boolean update(AgentCommand command) {
            if (rejectRoutedUpdate && command.status() == CommandStatus.ROUTED) {
                AgentCommand current = commands.get(command.commandId());
                if (current != null && !current.status().terminal()) {
                    commands.put(command.commandId(), current.completed(CommandStatus.UNKNOWN, null,
                            NetworkErrorCode.UNKNOWN.wire(), command.createdAt()));
                }
                return false;
            }
            commands.put(command.commandId(), command);
            return true;
        }

        @Override
        public Optional<AgentCommand> findById(String commandId) {
            return Optional.ofNullable(commands.get(commandId));
        }

        @Override
        public Optional<AgentCommand> findIdempotent(String sourceRef, String targetAgentId, String idempotencyKey) {
            return commands.values().stream()
                    .filter(c -> c.sourceRef().equals(sourceRef)
                            && c.targetAgentId().equals(targetAgentId)
                            && idempotencyKey.equals(c.idempotencyKey()))
                    .findFirst();
        }

        @Override
        public List<AgentCommand> findByIds(Collection<String> commandIds) {
            return commandIds.stream().map(commands::get).filter(java.util.Objects::nonNull)
                    .sorted(Comparator.comparing(AgentCommand::createdAt)).toList();
        }

        @Override
        public List<String> completeAll(Collection<String> commandIds, CommandStatus terminal, String resultRef,
                                        String errorCode, Instant completedAt) {
            List<String> transitioned = new ArrayList<>();
            for (String id : commandIds) {
                AgentCommand command = commands.get(id);
                if (command != null && !command.status().terminal()) {
                    commands.put(id, command.completed(terminal, resultRef, errorCode, completedAt));
                    transitioned.add(id);
                }
            }
            return transitioned;
        }

        @Override
        public List<AgentCommand> findExpired(Instant now) {
            return commands.values().stream()
                    .filter(command -> !command.status().terminal())
                    .filter(command -> command.deadlineAt() != null && !command.deadlineAt().isAfter(now))
                    .toList();
        }

        @Override
        public List<AgentCommand> list() {
            return new ArrayList<>(commands.values());
        }
    }

    static final class RecordingTransport implements AgentTransport {
        final List<String> online = new ArrayList<>();
        final List<CommandFrame> sent = new ArrayList<>();
        final List<Map.Entry<String, ResultNotice>> sourceResults = new ArrayList<>();

        @Override
        public Optional<RouteTarget> resolve(String agentId) {
            return online.contains(agentId) ? Optional.of(new RouteTarget("conn-1", 1)) : Optional.empty();
        }

        @Override
        public void send(CommandFrame frame, RouteTarget target) {
            sent.add(frame);
        }

        @Override
        public void deliverResultToSource(String sourceAgentId, ResultNotice notice) {
            sourceResults.add(Map.entry(sourceAgentId, notice));
        }
    }

    static final class InMemoryAuditStore implements AuditStore {
        final List<AuditRecord> records = new ArrayList<>();

        @Override
        public void append(AuditRecord record) {
            records.add(record);
        }

        @Override
        public List<AuditRecord> list() {
            return records;
        }
    }
}
