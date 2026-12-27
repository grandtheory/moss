package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.grandtheory.lattice.sdk.node.CommandDecision;
import cn.grandtheory.lattice.sdk.node.CommandReply;
import cn.grandtheory.lattice.sdk.node.NodeCommandRequest;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.ControllableTurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.Fixture;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.RecordingSender;

/** T3.2/T3.3/T7.2/T8.1/T8.2：命令分发、错误信封、幂等、sourceRef 与伪造来源。 */
class ProjectAgentCommandDispatcherTest {

    @TempDir
    Path tempDir;

    @Test
    void errorEnvelopesAckOrderAndSourceRefPolicy() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("errors"), "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations, Clock.system());

            sender.handleCommand(frame("cmd-unknown", "nope", Map.of(),
                    "main-agent:alice", null));
            Map<String, Object> unknownResult = sender.awaitResult("cmd-unknown", 2000);
            assertThat(sender.frames("ack")).anySatisfy(ack ->
                    assertThat(ack).containsEntry("commandId", "cmd-unknown")
                            .containsEntry("accepted", true));
            assertThat(topError(unknownResult)).containsEntry("code", "E_UNSUPPORTED");
            assertThat(innerError(unknownResult)).containsEntry("code", "E_UNSUPPORTED")
                    .containsEntry("retryable", false);

            sender.handleCommand(frame("cmd-hidden", "project.create",
                    Map.of("title", "越权项目"), "other", "corr-1"));
            Map<String, Object> hiddenResult = sender.awaitResult("cmd-hidden", 2000);
            assertThat(topError(hiddenResult)).containsEntry("code", "E_FORBIDDEN");
            assertThat(innerError(hiddenResult)).containsEntry("code", "E_FORBIDDEN")
                    .containsEntry("retryable", false);
            assertThat(innerResult(hiddenResult)).containsEntry("correlationId", "corr-1");

            // headers 中的伪造 sourceRef 不改变可见性。
            Map<String, Object> spoofed = frame("cmd-spoof", "project.create",
                    Map.of("title", "伪造项目"), "other", null);
            spoofed.put("headers", Map.of("sourceRef", "main-agent:alice"));
            sender.handleCommand(spoofed);
            assertThat(topError(sender.awaitResult("cmd-spoof", 2000)))
                    .containsEntry("code", "E_FORBIDDEN");

            // 允许来源访问只读 operation 成功，且成功 result 不带 error。
            sender.handleCommand(frame("cmd-list", "project.list", Map.of(),
                    "main-agent:alice", "corr-list"));
            Map<String, Object> success = sender.awaitResult("cmd-list", 2000);
            assertThat(success).doesNotContainKey("error");
            assertThat(innerResult(success)).containsEntry("accepted", true)
                    .containsEntry("correlationId", "corr-list");
            assertThat(cast(success.get("result"))).containsKey("result");

            // 白名单 sourceRef 仍可建项目。
            sender.handleCommand(frame("cmd-create", "project.create",
                    Map.of("title", "合法项目"), "main-agent:alice", null));
            Map<String, Object> created = sender.awaitResult("cmd-create", 2000);
            assertThat(innerResult(created)).containsEntry("accepted", true);
            assertThat(cast(innerResult(created).get("result")))
                    .containsKey("projectId");
            Map<String, Object> listed = cast(innerResult(success).get("result"));
            assertThat((List<?>) listed.get("items")).isEmpty();
        }
    }

    @Test
    void frameValidationDeadlineAndDuplicateCommandId() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("commands"), "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations, Clock.system());

            Map<String, Object> missing = frame("cmd-missing", "project.list", Map.of(),
                    "main-agent:alice", null);
            missing.remove("commandId");
            sender.handleCommand(missing);
            assertThat(sender.frames("ack")).isEmpty();
            assertThat(sender.frames("error").getFirst()).containsEntry("code", "E_VALIDATION");

            Map<String, Object> badArgs = frame("cmd-bad-args", "project.list",
                    Map.of(), "main-agent:alice", null);
            badArgs.put("args", List.of("not-object"));
            sender.handleCommand(badArgs);
            assertThat(sender.frames("error").getLast()).containsEntry("code", "E_VALIDATION");

            Map<String, Object> stale = frame("cmd-stale", "project.list", Map.of(),
                    "main-agent:alice", null);
            stale.put("epoch", 99L);
            sender.handleCommand(stale);
            assertThat(sender.frames("error").getLast()).containsEntry("code", "E_CONFLICT");

            Map<String, Object> expired = frame("cmd-expired", "project.create",
                    Map.of("title", "不应创建"), "main-agent:alice", null);
            expired.put("deadlineAt", Instant.now().minusSeconds(5).toString());
            sender.handleCommand(expired);
            Map<String, Object> expiredResult = sender.awaitResult("cmd-expired", 2000);
            assertThat(topError(expiredResult)).containsEntry("code", "E_TIMEOUT");
            assertThat(innerError(expiredResult)).containsEntry("code", "E_TIMEOUT")
                    .containsEntry("retryable", true);

            Map<String, Object> badDeadline = frame("cmd-bad-deadline", "project.list",
                    Map.of(), "main-agent:alice", null);
            badDeadline.put("deadlineAt", "not-an-instant");
            sender.handleCommand(badDeadline);
            // SDK 1.2 在进入 handler 前完成命令帧校验，畸形 deadlineAt 直接回 error 帧。
            assertThat(sender.frames("error").getLast())
                    .containsEntry("code", "E_VALIDATION")
                    .containsEntry("commandId", "cmd-bad-deadline");
            assertThat(sender.frames("result")).noneMatch(result ->
                    "cmd-bad-deadline".equals(result.get("commandId")));

            // commandId 重投：同结果、副作用仅一次。
            Map<String, Object> create = frame("cmd-dup", "project.create",
                    Map.of("title", "幂等项目"), "main-agent:alice", "corr-dup");
            sender.handleCommand(create);
            Map<String, Object> first = sender.awaitResult("cmd-dup", 2000);
            String projectId = (String) cast(cast(innerResult(first).get("result")))
                    .get("projectId");
            int resultsBefore = sender.frames("result").size();
            sender.handleCommand(create);
            awaitCondition(() -> sender.frames("result").size() >= resultsBefore + 1, 2000);
            Map<String, Object> second = sender.frames("result").stream()
                    .filter(frame -> "cmd-dup".equals(frame.get("commandId")))
                    .reduce((firstFrame, lastFrame) -> lastFrame)
                    .orElseThrow();
            assertThat(sender.frames("result")).hasSize(resultsBefore + 1);
            assertThat(cast(cast(innerResult(second).get("result"))).get("projectId"))
                    .isEqualTo(projectId);
            assertThat(sender.frames("ack").stream()
                    .filter(ack -> "cmd-dup".equals(ack.get("commandId")))).hasSize(1);
            List<?> projects = (List<?>) cast(cast(f.invoke("project.list",
                    Map.of("limit", 100)).payload())).get("items");
            assertThat(projects).hasSize(1);
        }
    }

    @Test
    void inProgressDuplicateAcksWithoutSecondExecution() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.autoComplete = false;
        executor.acceptBeforeBlock = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("in-progress"),
                "happy", executor)) {
            String projectId = (String) cast(f.invoke("project.create",
                    Map.of("title", "轮次项目")).payload()).get("projectId");
            String sessionId = (String) cast(f.invoke("session.create",
                    Map.of("projectId", projectId)).payload()).get("sessionId");
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations, Clock.system());
            Map<String, Object> append = frame("cmd-append", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "hello",
                            "requestId", "req-1"), "main-agent:alice", "corr-msg");
            sender.handleCommand(append);
            ControllableTurnExecutor.Call call = executor.awaitCall(0, 2000);
            assertThat(call.text).isEqualTo("hello");
            assertThat(sender.frames("ack").stream()
                    .filter(ack -> "cmd-append".equals(ack.get("commandId")))).hasSize(1);
            assertThat(sender.frames("result")).isEmpty();

            // 受理前在途：同 commandId 重投只重发 ack，不发起第二轮。
            sender.handleCommand(append);
            assertThat(sender.frames("ack").stream()
                    .filter(ack -> "cmd-append".equals(ack.get("commandId")))).hasSize(2);
            assertThat(sender.frames("result")).isEmpty();
            assertThat(executor.calls).hasSize(1);

            call.accept();
            Map<String, Object> accepted = sender.awaitResult("cmd-append", 3000);
            assertThat(innerResult(accepted)).containsEntry("accepted", true);
            call.complete(new io.github.grandtheory.moss.application.port.TurnResult(
                    io.github.grandtheory.moss.application.port.TurnResult.Status.FINISHED,
                    "done", null, new io.github.grandtheory.moss.application.port.Usage(1, 1)));
            awaitCondition(() -> !f.turns.isRunning(sessionId), 2000);

            // 终态后重投：返回同一 result，不重复执行。
            int resultFramesBefore = sender.frames("result").size();
            sender.handleCommand(append);
            awaitCondition(() -> sender.frames("result").size() >= resultFramesBefore + 1, 2000);
            Map<String, Object> replay = sender.frames("result").stream()
                    .filter(frame -> "cmd-append".equals(frame.get("commandId")))
                    .reduce((firstFrame, lastFrame) -> lastFrame)
                    .orElseThrow();
            assertThat(cast(innerResult(replay).get("result")))
                    .isEqualTo(cast(innerResult(accepted).get("result")));
            assertThat(executor.calls).hasSize(1);
        }
    }

    @Test
    void todoUpdateResolvedByUsesOnlyTopLevelSourceRef() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("spoof"), "happy", executor)) {
            String projectId = (String) cast(f.invoke("project.create",
                    Map.of("title", "来源项目")).payload()).get("projectId");
            String todoId = (String) cast(f.invoke("todo.create",
                    Map.of("projectId", projectId, "title", "来源待办")).payload())
                    .get("todoId");
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations, Clock.system());
            Map<String, Object> update = frame("cmd-todo", "todo.update",
                    Map.of("todoId", todoId, "state", "RESOLVED"),
                    "main-agent:alice", null);
            update.put("headers", Map.of("sourceRef", "evil"));
            update.put("sourceAgentId", "evil-agent");
            sender.handleCommand(update);
            Map<String, Object> result = sender.awaitResult("cmd-todo", 2000);
            Map<String, Object> todo = cast(cast(innerResult(result).get("result")));
            assertThat(todo).containsEntry("state", "RESOLVED")
                    .containsEntry("resolvedBy", "main-agent:alice");
        }
    }

    @Test
    void concurrentWindowHandleDuplicateWaitsSameResultAndAfterResultFiresOnce() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = false;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("race-handle"), "happy", executor)) {
            String projectId = (String) cast(f.invoke("project.create",
                    Map.of("title", "竞态项目")).payload()).get("projectId");
            String sessionId = (String) cast(f.invoke("session.create",
                    Map.of("projectId", projectId)).payload()).get("sessionId");
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations, Clock.system());
            NodeCommandRequest request = new NodeCommandRequest(
                    "cmd-race", "corr-race", null, "main-agent:alice", "main-agent",
                    "agent-project-alice", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "hello",
                            "requestId", "req-race"),
                    Map.of(), null);
            var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
            try {
                var first = pool.submit(() -> dispatcher.handle(request));
                ControllableTurnExecutor.Call call = executor.awaitCall(0, 3000);
                assertThat(dispatcher.beforeAck(request).action())
                        .isEqualTo(CommandDecision.Action.ACK_ONLY);
                var second = pool.submit(() -> dispatcher.handle(request));
                Thread.sleep(100);
                assertThat(second.isDone()).isFalse();
                call.accept();
                call.complete("done");
                CommandReply firstReply = first.get(3, java.util.concurrent.TimeUnit.SECONDS);
                CommandReply secondReply = second.get(3, java.util.concurrent.TimeUnit.SECONDS);
                assertThat(firstReply.failed()).isFalse();
                assertThat(secondReply.result()).isEqualTo(firstReply.result());
                assertThat(executor.calls).hasSize(1);
                // 模拟 SDK：result 发出后执行 afterResult（第二条只有内部收口动作）。
                firstReply.afterResult().run();
                secondReply.afterResult().run();
                assertThat(dispatcher.awaitIdle(Duration.ofMillis(300))).isTrue();

                CommandDecision replay = dispatcher.beforeAck(request);
                assertThat(replay.action()).isEqualTo(CommandDecision.Action.RESULT_ONLY);
                assertThat(replay.reply().result()).isEqualTo(firstReply.result());
                replay.reply().afterResult().run();
                assertThat(dispatcher.awaitIdle(Duration.ofMillis(300))).isTrue();
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void shutdownResultOnlyStaysInFlightUntilAfterResultRuns() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("shutdown-counted"),
                "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations, Clock.system());
            NodeCommandRequest request = new NodeCommandRequest(
                    "cmd-late", null, null, "main-agent:alice", null, null,
                    "project.list", Map.of(), Map.of(), null);
            dispatcher.beginShutdown();
            CommandDecision decision = dispatcher.beforeAck(request);
            assertThat(decision.action()).isEqualTo(CommandDecision.Action.RESULT_ONLY);
            assertThat(cast(decision.reply().error())).containsEntry("code", "E_UNAVAILABLE");
            assertThat(decision.reply().afterResult()).isNotNull();
            assertThat(dispatcher.awaitIdle(Duration.ofMillis(50))).isFalse();
            decision.reply().afterResult().run();
            assertThat(dispatcher.awaitIdle(Duration.ofMillis(300))).isTrue();
        }
    }

    @Test
    void beforeAckAckAndHandleReservesShutdownUntilResultAfterResultRuns() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("shutdown-admitted"),
                "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = sender.dispatcher(policy(), f.operations,
                    Clock.system());
            NodeCommandRequest request = new NodeCommandRequest(
                    "cmd-admitted", null, null, "main-agent:alice", null, null,
                    "project.list", Map.of(), Map.of(), null);
            CommandDecision decision = dispatcher.beforeAck(request);
            assertThat(decision.action()).isEqualTo(CommandDecision.Action.ACK_AND_HANDLE);
            dispatcher.beginShutdown();
            assertThat(dispatcher.awaitIdle(Duration.ofMillis(50))).isFalse();
            CommandReply reply = dispatcher.handle(request);
            assertThat(reply.failed()).isFalse();
            assertThat(cast(reply.result())).containsEntry("accepted", true);
            assertThat(reply.afterResult()).isNotNull();
            assertThat(dispatcher.awaitIdle(Duration.ofMillis(50))).isFalse();
            reply.afterResult().run();
            assertThat(dispatcher.awaitIdle(Duration.ofMillis(300))).isTrue();
        }
    }

    private static SourceRefPolicy policy() {
        return SourceRefPolicy.parse("main-agent:alice", null,
                ProjectOperationCatalog.names());
    }

    private static Map<String, Object> frame(String commandId, String operation,
                                             Map<String, Object> args,
                                             String sourceRef, String correlationId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "command");
        frame.put("commandId", commandId);
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        frame.put("sourceRef", sourceRef);
        frame.put("targetAgentId", "agent-project-alice");
        frame.put("operation", operation);
        frame.put("args", args);
        frame.put("headers", Map.of());
        frame.put("connectionId", "conn-1");
        frame.put("epoch", 1L);
        return frame;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> innerResult(Map<String, Object> frame) {
        return cast(frame.get("result"));
    }

    private static Map<String, Object> innerError(Map<String, Object> frame) {
        return cast(innerResult(frame).get("error"));
    }

    private static Map<String, Object> topError(Map<String, Object> frame) {
        return cast(frame.get("error"));
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition,
                                       long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out");
    }
}
