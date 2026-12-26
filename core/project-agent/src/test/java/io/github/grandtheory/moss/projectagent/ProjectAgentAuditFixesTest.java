package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.AttentionEnvelope;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.harness.UuidIdGenerator;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.projectagent.api.CommandContext;
import io.github.grandtheory.moss.projectagent.api.ErrorCodes;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.api.OperationOutcome;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.turns.SessionTurnRunner;
import io.github.grandtheory.moss.projectagent.turns.TurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.ControllableTurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.Fixture;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.RecordingOutbound;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.RecordingSender;

/** 第 6 关循环审计修复回归：事件顺序、幂等、游标、实时 Attention、大帧与关闭。 */
class ProjectAgentAuditFixesTest {

    @TempDir
    Path tempDir;

    @Test
    void storeOrderedPublishSendsLowerSequenceFirstAndHonorsHold() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);

        append(events, "s_order", "evt-history", "history");
        publisher.subscribe("sub-init", "session:s_order", 0L);
        outbound.events.clear();
        append(events, "s_order", "evt-a", "a");
        append(events, "s_order", "evt-b", "b");
        // 后写入的 b 先触发发布：必须按存储顺序先发 a 再发 b。
        publisher.onEvent(events.findByEventId("evt-b").orElseThrow());
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(2L, 3L);

        publisher.hold("s_order", "evt-c");
        append(events, "s_order", "evt-c", "c");
        append(events, "s_order", "evt-d", "d");
        publisher.onEvent(events.findByEventId("evt-d").orElseThrow());
        assertThat(outbound.events).hasSize(2);
        publisher.release("s_order", "evt-c");
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(2L, 3L, 4L, 5L);
    }

    @Test
    void subscribeAtLatestCursorDoesNotReplayHistoryOnNextLiveEvent() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        for (int i = 1; i <= 3; i++) {
            append(events, "s_cursor", "evt-c-" + i, "v" + i);
        }
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        publisher.subscribe("sub-at-latest", "session:s_cursor", 3L);
        assertThat(outbound.events).isEmpty();
        append(events, "s_cursor", "evt-c-4", "v4");
        publisher.onEvent(events.findByEventId("evt-c-4").orElseThrow());
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(4L);
    }

    @Test
    void replayPendingLowersBaselineSoReconnectResendsFromCursor() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        for (int i = 1; i <= 5; i++) {
            append(events, "s_rebase", "evt-r-" + i, "v" + i);
        }
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        publisher.prepare("s_rebase");
        publisher.subscribe("sub-rebase", "session:s_rebase", 0L);
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(1L, 2L, 3L, 4L, 5L);
        // 未收到 event_ack 时重连：基线已降到 0，应重发全部未确认事件，而不是跳过 1..4。
        publisher.onConnected();
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(1L, 2L, 3L, 4L, 5L, 1L, 2L, 3L, 4L, 5L);
    }

    @Test
    void fastFinishedTurnStaysActiveUntilAfterResultActivation() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = true;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("fast-finish"), "happy", executor)) {
            String projectId = createProject(f, "快速结束项目");
            String sessionId = createSession(f, projectId);
            OperationOutcome first = f.operations.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "fast",
                            "requestId", "req-fast"),
                    new CommandContext("main-agent:alice", "cmd-fast", "corr", null));
            ControllableTurnExecutor.Call call = executor.awaitCall(0, 3000);
            call.complete("done");
            ProjectAgentTestSupport.awaitCondition(() -> executor.calls.size() == 1,
                    1000, "call recorded");
            // 轮次已完成但尚未 activate：仍必须占用 activeTurns，第二个 append 应 busy。
            Thread.sleep(100);
            assertThat(f.turns.isRunning(sessionId)).isTrue();
            assertThatThrownBy(() -> f.operations.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "second",
                            "requestId", "req-second"),
                    new CommandContext("main-agent:alice", "cmd-second", "corr", null)))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.SESSION_BUSY);
            first.afterResult().run();
            assertThat(f.turns.isRunning(sessionId)).isFalse();
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "turn.ended")).hasSize(1);
        }
    }

    @Test
    void restartHistoryReplaysFromGatewaySubscribeAfterOrphanTurn() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        Map<String, Object> startedPayload = Map.of("turnId", "turn-orphan",
                "requestId", "req-old", "messageId", "msg-old");
        events.append(new SessionEvent(0, "evt-started", "t_default", "p_alice", null,
                "s_restart", SessionEventType.TURN_STARTED,
                io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(startedPayload),
                Instant.now()));
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        io.github.grandtheory.moss.projectagent.api.InstanceIdentity identity =
                new io.github.grandtheory.moss.projectagent.api.InstanceIdentity(
                        "t_default", "p_alice", "ws_1", "p_alice@t_default");
        EventRecorder recorder = new EventRecorder(events, publisher, Clock.system(),
                new io.github.grandtheory.moss.harness.UuidIdGenerator(), identity);
        Map<String, Object> endedPayload = new LinkedHashMap<>();
        endedPayload.put("turnId", "turn-orphan");
        endedPayload.put("status", "INTERRUPTED");
        endedPayload.put("finalText", "");
        endedPayload.put("finalTextTruncated", false);
        endedPayload.put("error", "project agent restarted");
        recorder.append("s_restart", null, SessionEventType.TURN_ENDED,
                endedPayload, null, null, "evt-interrupted");
        // 新进程不自动越过历史发送更高 seq；等 Gateway subscribe 游标再按序重放。
        assertThat(outbound.events).isEmpty();

        publisher.subscribe("sub-restart", "session:s_restart", 0L);
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(1L, 2L);
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::type)
                .containsExactly("turn.started", "turn.ended");
    }

    @Test
    void unknownStreamWithHistoryReplaysAllEventsInOrderOnSubscribe() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        append(events, "s_hist", "evt-1", "one");
        append(events, "s_hist", "evt-2", "two");
        append(events, "s_hist", "evt-3", "three");
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        // 未 prepare、无 subscribe：乱序 onEvent 不应越过历史先发高 seq，也不丢任何事件。
        publisher.onEvent(events.findByEventId("evt-3").orElseThrow());
        publisher.onEvent(events.findByEventId("evt-2").orElseThrow());
        assertThat(outbound.events).isEmpty();
        publisher.subscribe("sub-hist", "session:s_hist", 0L);
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(1L, 2L, 3L);
    }

    @Test
    void concurrentSameRequestIdDifferentMessageReturnsConflict() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = false;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("concurrent"), "happy", executor)) {
            String projectId = createProject(f, "并发项目");
            String sessionId = createSession(f, projectId);
            CountDownLatch started = new CountDownLatch(1);
            AtomicReference<OperationOutcome> firstOutcome = new AtomicReference<>();
            AtomicReference<Throwable> firstFailure = new AtomicReference<>();
            Thread first = Thread.ofVirtual().start(() -> {
                started.countDown();
                try {
                    firstOutcome.set(f.operations.invoke("session.message.append",
                            Map.of("sessionId", sessionId, "message", "a",
                                    "requestId", "req-same"),
                            new CommandContext("main-agent:alice", "cmd-a", "corr", null)));
                } catch (Throwable failure) {
                    firstFailure.set(failure);
                }
            });
            started.await(2, TimeUnit.SECONDS);
            ControllableTurnExecutor.Call call = executor.awaitCall(0, 3000);
            assertThatThrownBy(() -> f.operations.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "b",
                            "requestId", "req-same"),
                    new CommandContext("main-agent:alice", "cmd-b", "corr", null)))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.CONFLICT);
            call.accept();
            call.complete("done");
            first.join(3000);
            assertThat(firstFailure.get()).isNull();
            assertThat(firstOutcome.get()).isNotNull();
            if (firstOutcome.get().afterResult() != null) {
                firstOutcome.get().afterResult().run();
            }
        }
    }

    @Test
    void markReadRepeatedNoopAndConcurrentCallDoesNotRegress() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("markread"), "happy", executor)) {
            String projectId = createProject(f, "已读项目");
            String sessionId = createSession(f, projectId);
            String streamId = "session:" + sessionId;

            Map<String, Object> first = view(f.invoke("session.markRead",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(first).containsEntry("unread", false);
            long afterFirst = ((Number) first.get("lastReadSequence")).longValue();
            assertThat(afterFirst).isPositive();
            assertThat(ProjectAgentTestSupport.eventsOfType(f.outbound, streamId, "session.read"))
                    .hasSize(1);

            Map<String, Object> second = view(f.invoke("session.markRead",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(((Number) second.get("lastReadSequence")).longValue())
                    .isEqualTo(afterFirst);
            assertThat(ProjectAgentTestSupport.eventsOfType(f.outbound, streamId, "session.read"))
                    .hasSize(1);

            // 产生一个更新的非 read 事件，再并发推进游标：不能回落。
            f.invoke("session.rename", Map.of("sessionId", sessionId, "title", "新标题"));
            long latestBefore = f.events.latestSeq(sessionId);
            Map<String, Object> explicitFirst = view(f.invoke("session.markRead",
                    Map.of("sessionId", sessionId, "upToSequence", 999_999L)).payload());
            long afterExplicit = ((Number) explicitFirst.get("lastReadSequence")).longValue();
            int readsAfterExplicit = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "session.read").size();
            Map<String, Object> explicitRetry = view(f.invoke("session.markRead",
                    Map.of("sessionId", sessionId, "upToSequence", 999_999L)).payload());
            assertThat(((Number) explicitRetry.get("lastReadSequence")).longValue())
                    .isEqualTo(afterExplicit);
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "session.read")).hasSize(readsAfterExplicit);
            CountDownLatch start = new CountDownLatch(1);
            List<Throwable> failures = new ArrayList<>();
            Thread one = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    f.invoke("session.markRead", Map.of("sessionId", sessionId,
                            "upToSequence", 1L));
                } catch (Throwable failure) {
                    synchronized (failures) {
                        failures.add(failure);
                    }
                }
            });
            Thread two = Thread.ofVirtual().start(() -> {
                try {
                    start.await();
                    f.invoke("session.markRead", Map.of("sessionId", sessionId,
                            "upToSequence", 999_999L));
                } catch (Throwable failure) {
                    synchronized (failures) {
                        failures.add(failure);
                    }
                }
            });
            start.countDown();
            one.join(3000);
            two.join(3000);
            assertThat(failures).isEmpty();
            Map<String, Object> after = view(f.invoke("session.get",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(((Number) after.get("lastReadSequence")).longValue())
                    .isGreaterThanOrEqualTo(latestBefore);
        }
    }

    @Test
    void cursorFromDifferentFilterIsRejected() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cursor"), "happy", executor)) {
            createProject(f, "项目一");
            createProject(f, "项目二");
            Map<String, Object> page = view(f.invoke("project.list",
                    Map.of("limit", 1)).payload());
            String cursor = (String) page.get("nextCursor");
            assertThat(cursor).isNotBlank();
            assertThatThrownBy(() -> f.invoke("project.list",
                    Map.of("limit", 1, "archived", "hide", "cursor", cursor)))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.VALIDATION);
        }
    }

    @Test
    void extraIdentityFieldsInArgsAreRejectedByStrictSchema() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("args-spoof"), "happy", executor)) {
            String projectId = createProject(f, "参数严格项目");
            assertThatThrownBy(() -> f.invoke("project.get", Map.of(
                    "projectId", projectId, "sourceRef", "main-agent:alice")))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.VALIDATION);
        }
    }

    @Test
    void todoExpiredAndApprovalEventsArePublishedLive() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("live-attention"), "happy", executor)) {
            String projectId = createProject(f, "待办项目");
            String sessionId = createSession(f, projectId);
            String streamId = "session:" + sessionId;

            f.invoke("todo.create", Map.of(
                    "projectId", projectId, "sessionId", sessionId,
                    "title", "即将过期", "expiresAt",
                    Instant.now().plusMillis(120).toString()));
            Thread.sleep(200);
            f.invoke("todo.list", Map.of("sessionId", sessionId, "state", "all"));
            ProjectAgentTestSupport.awaitCondition(
                    () -> !ProjectAgentTestSupport.eventsOfType(
                            f.outbound, streamId, "todo.expired").isEmpty(),
                    2000, "live todo.expired");
            assertThat(ProjectAgentTestSupport.eventsOfType(f.outbound, streamId, "todo.expired"))
                    .hasSize(1);

            f.attention.emit(f.principal, new AttentionEnvelope(1, "moss.tools", "TOOL_APPROVAL",
                    "需要审批", "执行 bash", projectId, sessionId,
                    "[]", true, null, null, "null"));
            ProjectAgentTestSupport.awaitCondition(
                    () -> !ProjectAgentTestSupport.eventsOfType(
                            f.outbound, streamId, "approval.requested").isEmpty(),
                    2000, "live approval.requested");
        }
    }

    @Test
    void oversizedResultReturnsValidationInsteadOfSilentDrop() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("oversize"), "happy", executor)) {
            String big = "x".repeat(8000);
            for (int i = 0; i < 20; i++) {
                f.invoke("project.create", Map.of(
                        "title", "大项目-" + i, "description", big, "instructions", big));
            }
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = new CommandDispatcher(policy(), f.operations,
                    sender, Clock.system());
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("v", 1);
            frame.put("type", "command");
            frame.put("commandId", "cmd-big");
            frame.put("connectionId", "conn-1");
            frame.put("epoch", 1L);
            frame.put("sourceRef", "main-agent:alice");
            frame.put("operation", "project.list");
            frame.put("args", Map.of());
            dispatcher.handleCommand(frame);
            Map<String, Object> result = sender.awaitResult("cmd-big", 3000);
            Map<String, Object> error = cast(result.get("error"));
            assertThat(error).containsEntry("code", ErrorCodes.VALIDATION);
            assertThat(String.valueOf(error.get("message"))).contains("256KiB");
            assertThat(cast(cast(result.get("result")).get("error")))
                    .containsEntry("code", ErrorCodes.VALIDATION)
                    .containsEntry("retryable", false);
        }
    }

    @Test
    void legacyAbortedUserTurnNormalizesToStoppedAndTruncatesFinalText() {
        EventProjector projector = new EventProjector(null, null);
        String huge = "x".repeat(40_000);
        String payload = io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(Map.of(
                "reason", Map.of("kind", "aborted", "reason", Map.of("kind", "user")),
                "lastAssistantMessage", huge));
        SessionEvent legacy = new SessionEvent(1, "evt-legacy", "t_default", "p_alice", null,
                "s_legacy", SessionEventType.TURN_ENDED, payload, Instant.now());
        EventProjector.WireEvent wire = projector.project(legacy).orElseThrow();
        Map<String, Object> inner = cast(wire.payload());
        assertThat(inner).containsEntry("status", "STOPPED")
                .containsEntry("finalTextTruncated", true);
        assertThat(((String) inner.get("finalText")).getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .hasSize(32 * 1024);
    }

    @Test
    void dispatcherRejectsNewCommandsDuringShutdownAndWaitsForActiveTurn() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = false;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("shutdown"), "happy", executor)) {
            String projectId = createProject(f, "关闭项目");
            String sessionId = createSession(f, projectId);
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = new CommandDispatcher(policy(), f.operations,
                    sender, Clock.system());
            dispatcher.handleCommand(frame("cmd-turn", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "slow",
                            "requestId", "req-shutdown")));
            ControllableTurnExecutor.Call call = executor.awaitCall(0, 3000);
            dispatcher.beginShutdown();
            dispatcher.handleCommand(frame("cmd-late", "project.list", Map.of()));
            assertThat(sender.frames("error")).extracting(item -> item.get("code"))
                    .contains(ErrorCodes.UNAVAILABLE);
            assertThat(sender.frames("ack")).extracting(item -> item.get("commandId"))
                    .containsExactly("cmd-turn");

            call.accept();
            call.complete("done");
            sender.awaitResult("cmd-turn", 3000);
            assertThat(dispatcher.awaitIdle(Duration.ofSeconds(2))).isTrue();
            assertThat(f.turns.awaitIdle(Duration.ofSeconds(2))).isTrue();
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "turn.ended")).hasSize(1);
        }
    }

    @Test
    void operationExceptionMessagesAreTruncatedToContractLimit() {
        OperationException longMessage = ErrorCodes.error(ErrorCodes.VALIDATION,
                "x".repeat(2500));
        assertThat(longMessage.getMessage().codePointCount(0, longMessage.getMessage().length()))
                .isEqualTo(1000);
        assertThat(cast(longMessage.errorMap()).get("message"))
                .isEqualTo(longMessage.getMessage());
    }

    @Test
    void mainSessionAllowsMessageAppendWithoutProjectCheck() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("main-append"), "happy", executor)) {
            String mainSessionId = f.sessions.findMain(f.identity.tenantId(),
                    f.identity.principalId()).orElseThrow().sessionId();
            Map<String, Object> accepted = view(f.invoke("session.message.append",
                    Map.of("sessionId", mainSessionId, "message", "hello main",
                            "requestId", "req-main")).payload());
            assertThat(accepted).containsEntry("accepted", true);
        }
    }

    @Test
    void hugeSubscribeCursorDoesNotSuppressLaterEvents() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        for (int i = 1; i <= 5; i++) {
            append(events, "s_poison", "evt-p-" + i, "v" + i);
        }
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        publisher.prepare("s_poison");
        publisher.subscribe("sub-poison", "session:s_poison", Long.MAX_VALUE);
        assertThat(outbound.events).isEmpty();
        append(events, "s_poison", "evt-p-6", "v6");
        publisher.onEvent(events.findByEventId("evt-p-6").orElseThrow());
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(6L);
    }

    @Test
    void forgedEventAckDoesNotAdvanceSentCursor() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        append(events, "s_ack_guard", "evt-a-1", "v1");
        publisher.onEvent(events.findByEventId("evt-a-1").orElseThrow());
        assertThat(outbound.events).hasSize(1);
        publisher.onEventAck("session:s_ack_guard", "evt-a-1", Long.MAX_VALUE);
        publisher.onEventAck("session:s_ack_guard", "evt-missing", 1L);
        append(events, "s_ack_guard", "evt-a-2", "v2");
        publisher.onEvent(events.findByEventId("evt-a-2").orElseThrow());
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(1L, 2L);
    }

    @Test
    void oversizedProjectedEventIsSkippedWithoutStallingStream() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        append(events, "s_skip_big", "evt-big", "x".repeat(300_000));
        publisher.onEvent(events.findByEventId("evt-big").orElseThrow());
        assertThat(outbound.events).isEmpty();
        append(events, "s_skip_big", "evt-small", "ok");
        publisher.onEvent(events.findByEventId("evt-small").orElseThrow());
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(2L);
    }

    @Test
    void oversizedTurnEndedErrorIsTruncatedInProjection() {
        EventProjector projector = new EventProjector(null, null);
        String payload = io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(Map.of(
                "status", "FAILED", "error", "e".repeat(20_000)));
        SessionEvent event = new SessionEvent(1, "evt-error-big", "t_default", "p_alice", null,
                "s_err", SessionEventType.TURN_ENDED, payload, Instant.now());
        Map<String, Object> inner = cast(projector.project(event).orElseThrow().payload());
        assertThat(((String) inner.get("error"))
                .getBytes(java.nio.charset.StandardCharsets.UTF_8).length)
                .isLessThanOrEqualTo(4 * 1024);
    }

    @Test
    void commandReplayCacheRequiresSameSourceRefAndOperation() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cache-source"), "happy", executor)) {
            SourceRefPolicy both = SourceRefPolicy.parse(
                    "main-agent:alice,other-agent:alice", null, ProjectOperationCatalog.names());
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = new CommandDispatcher(both, f.operations,
                    sender, Clock.system());
            dispatcher.handleCommand(frame("cmd-cache", "project.create",
                    Map.of("title", "缓存项目")));
            Map<String, Object> first = sender.awaitResult("cmd-cache", 3000);
            String projectId = (String) cast(cast(first.get("result")).get("result"))
                    .get("projectId");
            assertThat(projectId).isNotBlank();

            Map<String, Object> other = frame("cmd-cache", "project.create",
                    Map.of("title", "越权缓存"));
            other.put("sourceRef", "other-agent:alice");
            dispatcher.handleCommand(other);
            ProjectAgentTestSupport.awaitCondition(
                    () -> sender.frames("result").size() >= 2, 3000, "second result");
            Map<String, Object> second = sender.frames("result").get(1);
            assertThat(cast(second.get("error"))).containsEntry("code", ErrorCodes.CONFLICT);
            assertThat(second.toString()).doesNotContain(projectId);
        }
    }

    @Test
    void commandReplayCacheDeniesSourceRefWithoutVisibility() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cache-forbidden"), "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = new CommandDispatcher(policy(), f.operations,
                    sender, Clock.system());
            dispatcher.handleCommand(frame("cmd-owned", "project.create",
                    Map.of("title", "已创建项目")));
            Map<String, Object> first = sender.awaitResult("cmd-owned", 3000);
            assertThat(cast(first.get("error"))).isNull();
            Map<String, Object> other = frame("cmd-owned", "project.create",
                    Map.of("title", "越权项目"));
            other.put("sourceRef", "other");
            dispatcher.handleCommand(other);
            ProjectAgentTestSupport.awaitCondition(
                    () -> sender.frames("result").size() >= 2, 3000, "second result");
            Map<String, Object> second = sender.frames("result").get(1);
            assertThat(cast(second.get("error"))).containsEntry("code", ErrorCodes.FORBIDDEN);
            assertThat(second.toString()).doesNotContain("projectId");
        }
    }

    @Test
    void operationsRejectWhenIdentityGuardFails() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("identity-guard"), "happy", executor)) {
            io.github.grandtheory.moss.harness.UuidIdGenerator ids =
                    new io.github.grandtheory.moss.harness.UuidIdGenerator();
            var guarded = new io.github.grandtheory.moss.projectagent.ops.ProjectAgentOperations(
                    f.identity, f.principal, f.context.workspace(), f.tasks, f.sessions,
                    f.attention, f.events, f.turns, f.recorder, ids, Clock.system(),
                    () -> {
                        throw new io.github.grandtheory.moss.domain.TenancyAccessException(
                                "Principal 已停用: " + f.principal.principalId());
                    });
            assertThatThrownBy(() -> guarded.invoke("project.list", Map.of(),
                    new CommandContext("main-agent:alice", "cmd-guard", "corr-guard", null)))
                    .isInstanceOf(io.github.grandtheory.moss.domain.TenancyAccessException.class);
        }
    }

    @Test
    void eventAckDuringBlockedReplaySendDoesNotBlockCaller() throws Exception {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        append(events, "s_nb", "evt-nb-1", "v1");
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Long> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound outbound =
                new io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound() {
                    @Override
                    public boolean isEstablished() {
                        return true;
                    }

                    @Override
                    public boolean sendEvent(String eventId, String streamId, long sequence,
                                             String commandId, String correlationId,
                                             Map<String, Object> envelope) {
                        sent.add(sequence);
                        entered.countDown();
                        try {
                            release.await(3, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        }
                        return true;
                    }
                };
        publisher.bind(outbound);
        Thread replay = new Thread(() -> publisher.subscribe("sub-nb", "session:s_nb", 0L));
        replay.start();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        long startedAt = System.nanoTime();
        publisher.onEventAck("session:s_nb", "evt-nb-1", 1L);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        assertThat(elapsedMs).isLessThan(500);
        release.countDown();
        replay.join(3000);
        assertThat(sent).containsExactly(1L);
    }

    @Test
    void unsubscribeBeforeReplayStartsCancelsReplay() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        append(events, "s_earl", "evt-earl-1", "v1");
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        publisher.prepareSubscription("sub-early");
        publisher.unsubscribe("sub-early");
        publisher.subscribe("sub-early", "session:s_earl", 0L);
        assertThat(outbound.events).isEmpty();
    }

    @Test
    void acceptTimeoutLeavesNoGhostAndAllowsNextTurn() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = false;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("accept-timeout"), "happy", executor)) {
            String projectId = createProject(f, "超时项目");
            String sessionId = createSession(f, projectId);
            assertThatThrownBy(() -> f.operations.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "timeout",
                            "requestId", "req-timeout"),
                    new CommandContext("main-agent:alice", "cmd-timeout", "corr-timeout",
                            Instant.now().plusMillis(60))))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.TIMEOUT);
            assertThat(f.turns.awaitIdle(Duration.ofSeconds(3))).isTrue();
            assertThat(f.events.listAfter(sessionId, 0, 10))
                    .extracting(SessionEvent::type)
                    .doesNotContain(SessionEventType.MESSAGE_APPENDED,
                            SessionEventType.TURN_STARTED, SessionEventType.TURN_ENDED);
            executor.acceptBeforeBlock = true;
            executor.autoComplete = true;
            Map<String, Object> accepted = view(f.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "next",
                            "requestId", "req-next")).payload());
            assertThat(accepted).containsEntry("accepted", true);
        }
    }

    @Test
    void concurrentSameRequestIdSameMessageSharesAcceptance() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = false;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("inflight-same"), "happy", executor)) {
            String projectId = createProject(f, "并发同请求项目");
            String sessionId = createSession(f, projectId);
            AtomicReference<Map<String, Object>> firstResult = new AtomicReference<>();
            AtomicReference<Map<String, Object>> secondResult = new AtomicReference<>();
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread first = new Thread(() -> {
                try {
                    firstResult.set(view(f.invoke("session.message.append", Map.of(
                            "sessionId", sessionId, "message", "same",
                            "requestId", "req-same")).payload()));
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            first.start();
            ControllableTurnExecutor.Call call = executor.awaitCall(0, 3000);
            Thread second = new Thread(() -> {
                try {
                    secondResult.set(view(f.invoke("session.message.append", Map.of(
                            "sessionId", sessionId, "message", "same",
                            "requestId", "req-same")).payload()));
                } catch (Throwable error) {
                    failure.set(error);
                }
            });
            second.start();
            Thread.sleep(100);
            call.accept();
            first.join(3000);
            second.join(3000);
            call.complete("done");
            assertThat(failure.get()).isNull();
            assertThat(executor.calls).hasSize(1);
            assertThat(secondResult.get()).isEqualTo(firstResult.get());
            long messageEvents = f.events.listAfter(sessionId, 0, 100).stream()
                    .filter(event -> event.type() == SessionEventType.MESSAGE_APPENDED)
                    .count();
            assertThat(messageEvents).isEqualTo(1);
            assertThat(f.turns.awaitIdle(Duration.ofSeconds(3))).isTrue();
        }
    }

    @Test
    void cancelWithoutReasonPreservesDshDefaultStopError() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cancel-default"), "happy", executor)) {
            String projectId = createProject(f, "取消原因项目");
            String sessionId = createSession(f, projectId);
            Map<String, Object> accepted = view(f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", "slow",
                    "requestId", "req-cancel-default")).payload());
            assertThat(accepted).containsEntry("accepted", true);
            Map<String, Object> cancelled = view(f.invoke("session.cancel",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(cancelled).containsEntry("cancelled", true);
            assertThat(f.turns.awaitIdle(Duration.ofSeconds(3))).isTrue();
            List<Map<String, Object>> ended = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "turn.ended");
            assertThat(ended).hasSize(1);
            assertThat((String) ended.getFirst().get("error")).contains("turn stopped by request");
        }
    }

    @Test
    void archivedFilterAcceptsOnlyDeclaredEnumExactly() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("archived-enum"), "happy", executor)) {
            createProject(f, "枚举项目");
            assertThatThrownBy(() -> f.invoke("project.list", Map.of("archived", "HIDE")))
                    .isInstanceOf(OperationException.class)
                    .extracting(error -> ((OperationException) error).code())
                    .isEqualTo(ErrorCodes.VALIDATION);
            assertThatThrownBy(() -> f.invoke("project.list", Map.of("archived", " ")))
                    .isInstanceOf(OperationException.class)
                    .extracting(error -> ((OperationException) error).code())
                    .isEqualTo(ErrorCodes.VALIDATION);
        }
    }

    @Test
    void identityTenancyFailuresMapToForbiddenNotSessionNotFound() {
        OperationException mapped = io.github.grandtheory.moss.projectagent.ops.CommandErrors.map(
                new io.github.grandtheory.moss.domain.TenancyAccessException(
                        "Principal 不存在或已停用: p_alice"));
        assertThat(mapped.code()).isEqualTo(ErrorCodes.FORBIDDEN);
        OperationException sessionMissing = io.github.grandtheory.moss.projectagent.ops.CommandErrors.map(
                new io.github.grandtheory.moss.domain.TenancyAccessException(
                        "Session 不存在: s_missing"));
        assertThat(sessionMissing.code()).isEqualTo(ErrorCodes.SESSION_NOT_FOUND);
    }

    @Test
    void firstAttentionEventOnFreshSessionIsPublishedLive() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("first-attention"), "happy", executor)) {
            createProject(f, "首条事件项目");
            createProject(f, "让全局序列前进");
            String mainSessionId = f.sessions.findMain(f.identity.tenantId(),
                    f.identity.principalId()).orElseThrow().sessionId();
            assertThat(f.events.listAfter(mainSessionId, 0, 10)).isEmpty();
            f.events.append(new SessionEvent(
                    0, "evt-first-attention", f.identity.tenantId(),
                    f.identity.principalId(), null, mainSessionId,
                    SessionEventType.ATTENTION_CREATED,
                    io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(Map.of(
                            "attentionId", "att_first", "producer", "moss.project-agent",
                            "kind", "TODO")),
                    Instant.now()));
            SessionEvent stored = f.events.findByEventId("evt-first-attention").orElseThrow();
            f.publisher.onEvent(stored);
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + mainSessionId, "todo.created")).hasSize(1);
        }
    }

    @Test
    void pathSanitizerRedactsKnownAndGenericAbsolutePaths() {
        String sanitized = io.github.grandtheory.moss.projectagent.api.PathSanitizer.sanitize(
                "failed at /opt/secret/dsh.log and C:\\Users\\alice\\key.txt under /workspace/root/x",
                "/workspace/root");
        assertThat(sanitized).doesNotContain("/opt/secret", "C:\\Users", "/workspace/root");
        assertThat(sanitized).contains("<path>");
        assertThat(io.github.grandtheory.moss.projectagent.api.PathSanitizer.sanitize(
                "see https://example.com/api/v1/items and /etc/passwd", "/workspace/root"))
                .contains("https://example.com/api/v1/items")
                .doesNotContain("/etc/passwd");
        assertThat(io.github.grandtheory.moss.projectagent.api.PathSanitizer.sanitize(
                "file:///Users/alice/secret.txt path:/etc/passwd "
                        + "https://example.com/~alice/private/file", "/workspace/root"))
                .doesNotContain("/Users/alice", "/etc/passwd")
                .contains("https://example.com/~alice/private/file");
    }

    @Test
    void cacheReplayRechecksIdentityLiveness() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cache-live"), "happy", executor)) {
            java.util.concurrent.atomic.AtomicBoolean disabled =
                    new java.util.concurrent.atomic.AtomicBoolean(false);
            var guarded = new io.github.grandtheory.moss.projectagent.ops.ProjectAgentOperations(
                    f.identity, f.principal, f.context.workspace(), f.tasks, f.sessions,
                    f.attention, f.events, f.turns, f.recorder,
                    new io.github.grandtheory.moss.harness.UuidIdGenerator(), Clock.system(),
                    () -> {
                        if (disabled.get()) {
                            throw new io.github.grandtheory.moss.domain.TenancyAccessException(
                                    "Principal 已停用: " + f.principal.principalId());
                        }
                    });
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = new CommandDispatcher(policy(), guarded,
                    sender, Clock.system());
            dispatcher.handleCommand(frame("cmd-replay-live", "project.list", Map.of()));
            Map<String, Object> first = sender.awaitResult("cmd-replay-live", 3000);
            assertThat(cast(first.get("error"))).isNull();
            disabled.set(true);
            dispatcher.handleCommand(frame("cmd-replay-live", "project.list", Map.of()));
            ProjectAgentTestSupport.awaitCondition(
                    () -> sender.frames("result").size() >= 2, 3000, "replay result");
            Map<String, Object> second = sender.frames("result").get(1);
            assertThat(cast(second.get("error"))).containsEntry("code", ErrorCodes.FORBIDDEN);
        }
    }

    @Test
    void liveEventDuringBlockedReplayDoesNotBlockProducerAndDeliversInOrder() throws Exception {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        append(events, "s_live_replay", "evt-lr-1", "v1");
        append(events, "s_live_replay", "evt-lr-2", "v2");
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        List<Long> sent = new java.util.concurrent.CopyOnWriteArrayList<>();
        io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound outbound =
                new io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound() {
                    @Override
                    public boolean isEstablished() {
                        return true;
                    }

                    @Override
                    public boolean sendEvent(String eventId, String streamId, long sequence,
                                             String commandId, String correlationId,
                                             Map<String, Object> envelope) {
                        sent.add(sequence);
                        if (sequence == 1L) {
                            entered.countDown();
                            try {
                                release.await(3, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        return true;
                    }
                };
        publisher.bind(outbound);
        Thread replay = new Thread(() -> publisher.subscribe("sub-lr", "session:s_live_replay", 0L));
        replay.start();
        assertThat(entered.await(2, TimeUnit.SECONDS)).isTrue();
        append(events, "s_live_replay", "evt-lr-3", "v3");
        SessionEvent third = events.findByEventId("evt-lr-3").orElseThrow();
        long startedAt = System.nanoTime();
        publisher.onEvent(third);
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startedAt);
        assertThat(elapsedMs).isLessThan(500);
        release.countDown();
        replay.join(3000);
        ProjectAgentTestSupport.awaitCondition(() -> sent.size() >= 3, 3000, "live event delivered");
        assertThat(sent).containsExactly(1L, 2L, 3L);
    }

    @Test
    void fastFinishedTurnWithPersistenceFailureReleasesActiveTurn() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = true;
        executor.autoComplete = true;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("persist-fail"), "happy", executor)) {
            String projectId = createProject(f, "持久化失败项目");
            String sessionId = createSession(f, projectId);
            InMemorySessionEventStore backing = new InMemorySessionEventStore();
            java.util.concurrent.atomic.AtomicBoolean failOnce =
                    new java.util.concurrent.atomic.AtomicBoolean(true);
            SessionEventStore failing = new SessionEventStore() {
                @Override
                public void append(SessionEvent event) {
                    backing.append(event);
                }

                @Override
                public void appendAll(List<SessionEvent> batch) {
                    if (failOnce.compareAndSet(true, false)) {
                        throw new IllegalStateException("disk full");
                    }
                    backing.appendAll(batch);
                }

                @Override
                public List<SessionEvent> listAfter(String sid, long seq, int limit) {
                    return backing.listAfter(sid, seq, limit);
                }

                @Override
                public Optional<SessionEvent> latestOfType(String sid, SessionEventType type) {
                    return backing.latestOfType(sid, type);
                }

                @Override
                public Optional<SessionEvent> findByEventId(String eventId) {
                    return backing.findByEventId(eventId);
                }

                @Override
                public long latestSeq(String sid) {
                    return backing.latestSeq(sid);
                }
            };
            WorkbenchEventService failEvents = new WorkbenchEventService(failing);
            EventPublisher publisher = new EventPublisher(failEvents, new EventProjector(null, null));
            EventRecorder recorder = new EventRecorder(failEvents, publisher, Clock.system(),
                    new UuidIdGenerator(), f.identity);
            SessionTurnRunner runner = new SessionTurnRunner(executor, f.sessions, f.tasks,
                    failEvents, recorder, f.identity, f.location.workspaceRoot());
            assertThatThrownBy(() -> runner.append(sessionId, "fast", "req-persist-fail",
                    new CommandContext("main-agent:alice", "cmd-pf", "corr", null)))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.UNAVAILABLE);
            ProjectAgentTestSupport.awaitCondition(() -> !runner.isRunning(sessionId),
                    2000, "active turn released after persistence failure");
            OperationOutcome next = runner.append(sessionId, "next", "req-after-fail",
                    new CommandContext("main-agent:alice", "cmd-next", "corr", null));
            assertThat(view(next.payload())).containsEntry("accepted", true);
            if (next.afterResult() != null) {
                next.afterResult().run();
            }
        }
    }

    @Test
    void cancelRetainsActiveTurnUntilStopCompletes() throws Exception {
        ControllableTurnExecutor delegate = new ControllableTurnExecutor();
        delegate.acceptBeforeBlock = true;
        delegate.autoComplete = false;
        CountDownLatch stopEntered = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        TurnExecutor blockingStop = new TurnExecutor() {
            @Override
            public io.github.grandtheory.moss.application.port.TurnResult submit(
                    String tenantId, String principalId, String sessionId, String text,
                    java.util.function.Consumer<io.github.grandtheory.moss.application.port.TurnEvent> events,
                    Runnable onAccepted) {
                return delegate.submit(tenantId, principalId, sessionId, text, events, onAccepted);
            }

            @Override
            public io.github.grandtheory.moss.application.port.TurnResult submit(
                    String tenantId, String principalId, String sessionId, String text,
                    java.util.function.Consumer<io.github.grandtheory.moss.application.port.TurnEvent> events,
                    Runnable onAccepted, java.util.function.BooleanSupplier cancelled) {
                return delegate.submit(tenantId, principalId, sessionId, text, events,
                        onAccepted, cancelled);
            }

            @Override
            public boolean stop(String sessionId) {
                stopEntered.countDown();
                try {
                    releaseStop.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return delegate.stop(sessionId);
            }
        };
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cancel-race"),
                "happy", blockingStop)) {
            String projectId = createProject(f, "取消竞态项目");
            String sessionId = createSession(f, projectId);
            f.invoke("session.message.append", Map.of("sessionId", sessionId,
                    "message", "first", "requestId", "req-cancel-race"));
            ControllableTurnExecutor.Call call = delegate.awaitCall(0, 3000);
            AtomicReference<Throwable> cancelFailure = new AtomicReference<>();
            Thread cancel = Thread.ofVirtual().start(() -> {
                try {
                    f.invoke("session.cancel", Map.of("sessionId", sessionId,
                            "reason", "user"));
                } catch (Throwable failure) {
                    cancelFailure.set(failure);
                }
            });
            assertThat(stopEntered.await(2, TimeUnit.SECONDS)).isTrue();
            call.complete("finished during cancel");
            Thread.sleep(150);
            assertThatThrownBy(() -> f.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "second",
                            "requestId", "req-cancel-race-2")))
                    .isInstanceOf(OperationException.class)
                    .extracting(failure -> ((OperationException) failure).code())
                    .isEqualTo(ErrorCodes.SESSION_BUSY);
            releaseStop.countDown();
            cancel.join(3000);
            assertThat(cancelFailure.get()).isNull();
            ProjectAgentTestSupport.awaitCondition(() -> !f.turns.isRunning(sessionId),
                    2000, "cancel cleanup");
        }
    }

    @Test
    void concurrentCancelCoalescesWithoutSecondStopOrReasonErase() throws Exception {
        ControllableTurnExecutor delegate = new ControllableTurnExecutor();
        delegate.acceptBeforeBlock = true;
        delegate.autoComplete = false;
        CountDownLatch stopEntered = new CountDownLatch(1);
        CountDownLatch releaseStop = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger stopCalls =
                new java.util.concurrent.atomic.AtomicInteger();
        TurnExecutor blockingStop = new TurnExecutor() {
            @Override
            public io.github.grandtheory.moss.application.port.TurnResult submit(
                    String tenantId, String principalId, String sessionId, String text,
                    java.util.function.Consumer<io.github.grandtheory.moss.application.port.TurnEvent> events,
                    Runnable onAccepted) {
                return delegate.submit(tenantId, principalId, sessionId, text, events, onAccepted);
            }

            @Override
            public io.github.grandtheory.moss.application.port.TurnResult submit(
                    String tenantId, String principalId, String sessionId, String text,
                    java.util.function.Consumer<io.github.grandtheory.moss.application.port.TurnEvent> events,
                    Runnable onAccepted, java.util.function.BooleanSupplier cancelled) {
                return delegate.submit(tenantId, principalId, sessionId, text, events,
                        onAccepted, cancelled);
            }

            @Override
            public boolean stop(String sessionId) {
                stopCalls.incrementAndGet();
                stopEntered.countDown();
                try {
                    releaseStop.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return delegate.stop(sessionId);
            }
        };
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("cancel-coalesce"),
                "happy", blockingStop)) {
            String projectId = createProject(f, "并发取消项目");
            String sessionId = createSession(f, projectId);
            Map<String, Object> accepted = view(f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", "first",
                    "requestId", "req-concurrent-cancel")).payload());
            String turnId = (String) accepted.get("turnId");
            delegate.awaitCall(0, 3000);
            AtomicReference<OperationOutcome> firstOutcome = new AtomicReference<>();
            AtomicReference<OperationOutcome> secondOutcome = new AtomicReference<>();
            AtomicReference<Throwable> firstFailure = new AtomicReference<>();
            AtomicReference<Throwable> secondFailure = new AtomicReference<>();
            Thread c1 = Thread.ofVirtual().start(() -> {
                try {
                    firstOutcome.set(f.invoke("session.cancel",
                            Map.of("sessionId", sessionId, "reason", "user")));
                } catch (Throwable failure) {
                    firstFailure.set(failure);
                }
            });
            assertThat(stopEntered.await(2, TimeUnit.SECONDS)).isTrue();
            Thread c2 = Thread.ofVirtual().start(() -> {
                try {
                    secondOutcome.set(f.invoke("session.cancel",
                            Map.of("sessionId", sessionId, "reason", "user")));
                } catch (Throwable failure) {
                    secondFailure.set(failure);
                }
            });
            Thread.sleep(200);
            assertThat(c2.isAlive()).isTrue();
            assertThat(stopCalls.get()).isEqualTo(1);
            releaseStop.countDown();
            c1.join(3000);
            c2.join(3000);
            assertThat(firstFailure.get()).isNull();
            assertThat(secondFailure.get()).isNull();
            assertThat(view(firstOutcome.get().payload()))
                    .containsEntry("cancelled", true)
                    .containsEntry("activeTurnId", turnId);
            assertThat(view(secondOutcome.get().payload()))
                    .containsEntry("cancelled", true)
                    .containsEntry("activeTurnId", turnId);
            assertThat(stopCalls.get()).isEqualTo(1);
            SessionEvent ended = f.events.listAfter(sessionId, 0, 100).stream()
                    .filter(event -> event.type() == SessionEventType.TURN_ENDED)
                    .findFirst().orElseThrow();
            Map<String, Object> endedPayload =
                    io.github.grandtheory.moss.projectagent.api.ApiViews.payloadOf(ended);
            assertThat(endedPayload).containsEntry("error", "user");
        }
    }

    @Test
    void escapedOversizedCommandIdFrameIsSkippedAndFollowingEventFlows() {
        InMemorySessionEventStore store = new InMemorySessionEventStore();
        WorkbenchEventService events = new WorkbenchEventService(store);
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("title", "ok");
        payload.put("previousTitle", "old");
        payload.put("commandId", "\"".repeat(140_000));
        events.append(new SessionEvent(0, "evt-esc-big", "t_default", "p_alice", null,
                "s_esc_big", SessionEventType.SESSION_TITLE_CHANGED,
                io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(payload),
                Instant.now()));
        publisher.onEvent(events.findByEventId("evt-esc-big").orElseThrow());
        assertThat(outbound.events).isEmpty();
        append(events, "s_esc_big", "evt-esc-small", "ok2");
        publisher.onEvent(events.findByEventId("evt-esc-small").orElseThrow());
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(2L);
    }

    @Test
    void oversizedCommandOrCorrelationIdIsRejectedBeforeExecution() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("id-caps"), "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = new CommandDispatcher(policy(), f.operations, sender, Clock.system());
            Map<String, Object> longCommand = frame("c".repeat(257), "project.list", Map.of());
            dispatcher.handleCommand(longCommand);
            Map<String, Object> longCorrelation = frame("cmd-corr-long", "project.list", Map.of());
            longCorrelation.put("correlationId", "r".repeat(257));
            dispatcher.handleCommand(longCorrelation);
            List<Map<String, Object>> errors = sender.frames("error");
            assertThat(errors).hasSize(2);
            assertThat(errors).allSatisfy(error ->
                    assertThat(error).containsEntry("code", ErrorCodes.VALIDATION));
            assertThat(errors.get(0)).doesNotContainKey("commandId");
            assertThat(errors.get(1).get("commandId")).isEqualTo("cmd-corr-long");
            assertThat(errors.get(1)).doesNotContainKey("correlationId");
            assertThat(sender.frames("ack")).isEmpty();
            assertThat(sender.frames("result")).isEmpty();
        }
    }

    private static SourceRefPolicy policy() {
        return SourceRefPolicy.parse("main-agent:alice", null,
                ProjectOperationCatalog.names());
    }

    private static Map<String, Object> frame(String commandId, String operation,
                                             Map<String, Object> args) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "command");
        frame.put("commandId", commandId);
        frame.put("connectionId", "conn-1");
        frame.put("epoch", 1L);
        frame.put("sourceRef", "main-agent:alice");
        frame.put("operation", operation);
        frame.put("args", args);
        return frame;
    }

    private static String createProject(Fixture f, String title) {
        return (String) view(f.invoke("project.create", Map.of("title", title))
                .payload()).get("projectId");
    }

    private static String createSession(Fixture f, String projectId) {
        return (String) view(f.invoke("session.create", Map.of("projectId", projectId))
                .payload()).get("sessionId");
    }

    private static void append(WorkbenchEventService events, String sessionId,
                               String eventId, String title) {
        Map<String, Object> payload = Map.of("title", title, "previousTitle", "old");
        events.append(new SessionEvent(0, eventId, "t_default", "p_alice", null,
                sessionId, SessionEventType.SESSION_TITLE_CHANGED,
                io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(payload),
                Instant.now()));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> view(Object payload) {
        return (Map<String, Object>) payload;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }
}
