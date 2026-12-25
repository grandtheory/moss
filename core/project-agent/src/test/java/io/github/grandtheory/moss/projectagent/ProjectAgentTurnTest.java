package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.Usage;
import io.github.grandtheory.moss.harness.UuidIdGenerator;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.ControllableTurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.Fixture;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.RecordingSender;
import io.github.grandtheory.moss.projectagent.turns.SessionRecovery;

/** T5：DSH 轮次执行、事件投影、幂等、busy、取消、恢复与产物。 */
class ProjectAgentTurnTest {

    @TempDir
    Path tempDir;

    @Test
    void happyToolTurnEmitsOrderedEventsAndIsIdempotent() throws Exception {
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("tool"), "tool", null)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = dispatcher(f, sender);
            String projectId = createProject(f, "工具项目");
            String sessionId = createSession(f, projectId, "工具会话");

            Map<String, Object> append = frame("cmd-append", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "hello", "requestId", "req-1"),
                    "corr-msg");
            dispatcher.handleCommand(append);
            Map<String, Object> result = sender.awaitResult("cmd-append", 5000);
            assertThat(result).doesNotContainKey("error");
            Map<String, Object> accepted = cast(innerResult(result).get("result"));
            assertThat(accepted).containsEntry("accepted", true)
                    .containsEntry("sessionId", sessionId)
                    .containsEntry("requestId", "req-1");
            String turnId = (String) accepted.get("turnId");
            String messageId = (String) accepted.get("messageId");
            assertThat(turnId).startsWith("turn_");
            assertThat(messageId).startsWith("msg_");
            List<Map<String, Object>> frames = sender.frames;
            int ackIndex = indexOfType(frames, "ack", "cmd-append");
            int resultIndex = indexOfType(frames, "result", "cmd-append");
            assertThat(ackIndex).isGreaterThanOrEqualTo(0).isLessThan(resultIndex);

            String streamId = "session:" + sessionId;
            awaitCondition(() -> ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").size() == 1, 5000);
            List<ProjectAgentTestSupport.RecordingOutbound.Wire> streamEvents =
                    f.outbound.events.stream()
                            .filter(wire -> streamId.equals(wire.streamId()))
                            .toList();
            List<String> types = streamEvents.stream()
                    .map(ProjectAgentTestSupport.RecordingOutbound.Wire::type).toList();
            assertThat(types).contains("session.created", "message.appended", "turn.started",
                    "tool.called", "tool.result", "turn.ended");
            int messageIndex = types.indexOf("message.appended");
            int startedIndex = types.indexOf("turn.started");
            int calledIndex = types.indexOf("tool.called");
            int toolResultIndex = types.indexOf("tool.result");
            int endedIndex = types.indexOf("turn.ended");
            assertThat(messageIndex).isLessThan(startedIndex);
            assertThat(startedIndex).isLessThan(calledIndex);
            assertThat(calledIndex).isLessThan(toolResultIndex);
            assertThat(toolResultIndex).isLessThan(endedIndex);
            long previous = Long.MIN_VALUE;
            for (ProjectAgentTestSupport.RecordingOutbound.Wire wire : streamEvents) {
                assertThat(wire.sequence()).isGreaterThan(previous);
                previous = wire.sequence();
            }
            Map<String, Object> turnEnded = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").getFirst();
            assertThat(turnEnded).containsEntry("turnId", turnId)
                    .containsEntry("requestId", "req-1")
                    .containsEntry("messageId", messageId)
                    .containsEntry("status", "FINISHED")
                    .containsEntry("finalText", "done: hello")
                    .containsEntry("finalTextTruncated", false)
                    .containsEntry("error", null);
            assertThat(cast(turnEnded.get("usage")))
                    .containsEntry("inputTokens", 3L).containsEntry("outputTokens", 5L);

            Map<String, Object> called = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "tool.called").getFirst();
            assertThat(called).containsEntry("toolName", "bash")
                    .containsEntry("callId", "call_1");
            assertThat(JsonSupport.toJson(called)).doesNotContain("secret-argument");
            Map<String, Object> toolResult = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "tool.result").getFirst();
            assertThat(toolResult).containsEntry("status", "COMPLETED")
                    .containsEntry("preview", "tool output preview");
            for (ProjectAgentTestSupport.RecordingOutbound.Wire wire : streamEvents) {
                if ("message.appended".equals(wire.type())
                        || "turn.started".equals(wire.type())
                        || "turn.ended".equals(wire.type())
                        || "tool.called".equals(wire.type())
                        || "tool.result".equals(wire.type())) {
                    assertThat(wire.commandId()).isEqualTo("cmd-append");
                    assertThat(wire.correlationId()).isEqualTo("corr-msg");
                }
            }

            Map<String, Object> sessionView = cast(f.invoke("session.get",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(sessionView).containsEntry("running", false)
                    .containsEntry("unread", true);
            Map<String, Object> lastTurn = cast(sessionView.get("lastTurn"));
            assertThat(lastTurn).containsEntry("turnId", turnId)
                    .containsEntry("status", "FINISHED")
                    .containsEntry("finalTextPreview", "done: hello")
                    .containsEntry("error", null);

            // 相同 requestId + 相同 message：同一受理结果、只启动一次 DSH、不重复写 message.appended。
            dispatcher.handleCommand(frame("cmd-append-2", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "hello",
                            "requestId", "req-1"), null));
            Map<String, Object> replay = cast(innerResult(
                    sender.awaitResult("cmd-append-2", 3000)).get("result"));
            assertThat(replay).containsEntry("turnId", turnId)
                    .containsEntry("messageId", messageId);
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "message.appended")).hasSize(1);

            // 同 requestId 不同 message：E_CONFLICT。
            dispatcher.handleCommand(frame("cmd-append-3", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "different",
                            "requestId", "req-1"), null));
            Map<String, Object> conflict = sender.awaitResult("cmd-append-3", 3000);
            assertThat(cast(conflict.get("error"))).containsEntry("code", "E_CONFLICT");
            assertThat(cast(innerResult(conflict).get("error")))
                    .containsEntry("retryable", false);

            Path log = f.location.workspaceRoot().resolve("v44-dsh-invocations.log");
            assertThat(Files.readString(log)).containsOnlyOnce("prompt hello");
        }
    }

    @Test
    void slowTurnBusyCancelAndResume() throws Exception {
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("slow"), "slow", null)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = dispatcher(f, sender);
            String projectId = createProject(f, "慢轮次项目");
            String sessionId = createSession(f, projectId, null);
            String streamId = "session:" + sessionId;

            dispatcher.handleCommand(frame("cmd-slow", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "first",
                            "requestId", "req-slow"), null));
            Map<String, Object> accepted = sender.awaitResult("cmd-slow", 5000);
            assertThat(cast(innerResult(accepted).get("result")))
                    .containsEntry("accepted", true);
            awaitCondition(() -> !ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.started").isEmpty()
                    && f.turns.isRunning(sessionId), 5000);
            assertThat(cast(f.invoke("session.get", Map.of("sessionId", sessionId))
                    .payload())).containsEntry("running", true);

            // 在途第二个不同 requestId → E_SESSION_BUSY。
            dispatcher.handleCommand(frame("cmd-busy", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "second",
                            "requestId", "req-busy"), null));
            Map<String, Object> busy = sender.awaitResult("cmd-busy", 5000);
            assertThat(cast(busy.get("error"))).containsEntry("code", "E_SESSION_BUSY");
            assertThat(cast(innerResult(busy).get("error")))
                    .containsEntry("retryable", true);

            // cancel 在途：同步返回 cancelled=true，流上收口 STOPPED + reason。
            dispatcher.handleCommand(frame("cmd-cancel", "session.cancel",
                    Map.of("sessionId", sessionId, "reason", "用户停止"), null));
            Map<String, Object> cancelled = cast(innerResult(
                    sender.awaitResult("cmd-cancel", 8000)).get("result"));
            assertThat(cancelled).containsEntry("accepted", true)
                    .containsEntry("cancelled", true);
            assertThat(cancelled.get("activeTurnId")).isNotNull();
            awaitCondition(() -> ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").stream()
                    .anyMatch(payload -> "STOPPED".equals(payload.get("status"))), 8000);
            Map<String, Object> stopped = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").stream()
                    .filter(payload -> "STOPPED".equals(payload.get("status")))
                    .findFirst().orElseThrow();
            assertThat(stopped).containsEntry("error", "用户停止");
            awaitCondition(() -> !f.turns.isRunning(sessionId), 3000);

            Map<String, Object> afterStop = cast(f.invoke("session.get",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(afterStop).containsEntry("running", false)
                    .containsEntry("status", "ACTIVE")
                    .containsEntry("resumable", true);
            assertThat(cast(afterStop.get("lastTurn")))
                    .containsEntry("status", "STOPPED")
                    .containsEntry("error", "用户停止");

            // 取消后仍可续跑下一条消息；释放 slow 场景。
            f.release();
            dispatcher.handleCommand(frame("cmd-resume", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "again",
                            "requestId", "req-resume"), null));
            Map<String, Object> resumed = sender.awaitResult("cmd-resume", 5000);
            assertThat(cast(innerResult(resumed).get("result")))
                    .containsEntry("accepted", true);
            awaitCondition(() -> ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").stream()
                    .anyMatch(payload -> "FINISHED".equals(payload.get("status"))), 8000);
            awaitCondition(() -> !f.turns.isRunning(sessionId), 3000);

            // 空闲 cancel：cancelled=false，不报错。
            dispatcher.handleCommand(frame("cmd-cancel-idle", "session.cancel",
                    Map.of("sessionId", sessionId), null));
            Map<String, Object> idle = cast(innerResult(
                    sender.awaitResult("cmd-cancel-idle", 3000)).get("result"));
            assertThat(idle).containsEntry("accepted", true)
                    .containsEntry("cancelled", false)
                    .containsEntry("activeTurnId", null);
        }
    }

    @Test
    void controllableTurnTruncatesFinalTextProjectsRawToolsAndReportsSubmitFailure()
            throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("controllable"),
                "happy", executor)) {
            RecordingSender sender = new RecordingSender();
            CommandDispatcher dispatcher = dispatcher(f, sender);
            String projectId = createProject(f, "可控项目");
            String sessionId = createSession(f, projectId, null);
            String streamId = "session:" + sessionId;

            dispatcher.handleCommand(frame("cmd-c", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "go", "requestId", "req-c"),
                    null));
            Map<String, Object> result = sender.awaitResult("cmd-c", 3000);
            assertThat(cast(innerResult(result).get("result")))
                    .containsEntry("accepted", true);
            ControllableTurnExecutor.Call call = executor.awaitCall(0, 2000);
            Map<String, Object> rawCall = new LinkedHashMap<>();
            rawCall.put("turn", 1);
            rawCall.put("callId", "c1");
            rawCall.put("name", "bash");
            rawCall.put("arguments", Map.of("command", "super-secret"));
            call.emit("tool/call", JsonSupport.toJson(Map.of(
                    "type", "tool/call", "data", rawCall)));
            Map<String, Object> rawResult = new LinkedHashMap<>();
            rawResult.put("turn", 1);
            rawResult.put("callId", "c1");
            rawResult.put("name", "bash");
            rawResult.put("status", "failed");
            rawResult.put("message", Map.of("content", List.of(
                    Map.of("type", "text", "text", "partial output"))));
            call.emit("tool/result", JsonSupport.toJson(Map.of(
                    "type", "tool/result", "data", rawResult)));
            call.emit("assistant/message", JsonSupport.toJson(Map.of(
                    "type", "assistant/message", "data", Map.of("turn", 1))));
            call.complete(new TurnResult(TurnResult.Status.FINISHED,
                    "z".repeat(40_000), null, new Usage(7, 9)));
            awaitCondition(() -> ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").size() == 1, 5000);
            Map<String, Object> ended = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").getFirst();
            assertThat(ended).containsEntry("finalTextTruncated", true)
                    .containsEntry("status", "FINISHED");
            String finalText = (String) ended.get("finalText");
            assertThat(finalText.getBytes(StandardCharsets.UTF_8).length)
                    .isLessThanOrEqualTo(32 * 1024);
            assertThat(cast(ended.get("usage")))
                    .containsEntry("inputTokens", 7L).containsEntry("outputTokens", 9L);
            Map<String, Object> called = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "tool.called").getFirst();
            assertThat(JsonSupport.toJson(called)).doesNotContain("super-secret");
            Map<String, Object> toolResult = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "tool.result").getFirst();
            assertThat(toolResult).containsEntry("status", "ERROR")
                    .containsEntry("preview", "partial output");
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "message.delta")).isEmpty();
            assertThat(f.outbound.events.stream()
                    .map(ProjectAgentTestSupport.RecordingOutbound.Wire::type))
                    .doesNotContain("message.delta");

            // 启动前失败：E_UNAVAILABLE，不写 message.appended/turn.started。
            executor.autoComplete = true;
            executor.failOnSubmit = true;
            int endedBefore = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended").size();
            dispatcher.handleCommand(frame("cmd-fail", "session.message.append",
                    Map.of("sessionId", sessionId, "message", "fail me",
                            "requestId", "req-fail"), null));
            Map<String, Object> failed = sender.awaitResult("cmd-fail", 3000);
            assertThat(cast(failed.get("error"))).containsEntry("code", "E_UNAVAILABLE");
            assertThat(cast(innerResult(failed).get("error")))
                    .containsEntry("retryable", true);
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "turn.ended")).hasSize(endedBefore);
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, streamId, "message.appended").stream()
                    .noneMatch(payload -> "fail me".equals(payload.get("text")))).isTrue();
        }
    }

    @Test
    void concurrentDifferentRequestIdsOnlyOneAccepted() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("race"),
                "happy", executor)) {
            String projectId = createProject(f, "并发项目");
            String sessionId = createSession(f, projectId, null);
            java.util.concurrent.CountDownLatch start =
                    new java.util.concurrent.CountDownLatch(1);
            CompletableFuture<Object> first = CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return appendOutcome(f, sessionId, "race-1", "a");
            });
            CompletableFuture<Object> second = CompletableFuture.supplyAsync(() -> {
                try {
                    start.await();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                return appendOutcome(f, sessionId, "race-2", "b");
            });
            start.countDown();
            int accepted = 0;
            int busy = 0;
            for (CompletableFuture<Object> future : List.of(first, second)) {
                Object outcome = future.get(5, java.util.concurrent.TimeUnit.SECONDS);
                if (outcome instanceof OperationException error) {
                    assertThat(error.code()).isEqualTo("E_SESSION_BUSY");
                    busy++;
                } else {
                    accepted++;
                }
            }
            assertThat(accepted).isEqualTo(1);
            assertThat(busy).isEqualTo(1);
            assertThat(executor.calls).hasSize(1);
            executor.calls.getFirst().complete("done");
            awaitCondition(() -> !f.turns.isRunning(sessionId), 3000);
        }
    }

    private static Object appendOutcome(Fixture f, String sessionId,
                                        String requestId, String message) {
        try {
            Map<String, Object> args = new LinkedHashMap<>();
            args.put("sessionId", sessionId);
            args.put("message", message);
            args.put("requestId", requestId);
            f.invoke("session.message.append", args);
            return Map.of("accepted", true);
        } catch (OperationException error) {
            return error;
        }
    }

    @Test
    void cancelReportsUnavailableWhenStopFails() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.autoComplete = false;
        executor.stopResult = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("stop-fail"),
                "happy", executor)) {
            String projectId = createProject(f, "停止失败项目");
            String sessionId = createSession(f, projectId, null);
            f.invoke("session.message.append", Map.of("sessionId", sessionId,
                    "message", "hi", "requestId", "req-stop"));
            executor.awaitCall(0, 2000);
            awaitCondition(() -> f.turns.isRunning(sessionId), 2000);
            assertThatThrownBy(() -> f.invoke("session.cancel",
                    Map.of("sessionId", sessionId)))
                    .isInstanceOfSatisfying(OperationException.class, error -> {
                        assertThat(error.code()).isEqualTo("E_UNAVAILABLE");
                        assertThat(error.retryable()).isTrue();
                    });
        }
    }

    @Test
    void recoveryAddsInterruptedTurnIdempotentlyAndArtifactsAreScoped() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("recovery"),
                "happy", executor)) {
            String projectId = createProject(f, "恢复项目");
            String sessionId = createSession(f, projectId, null);
            Map<String, Object> started = new LinkedHashMap<>();
            started.put("turnId", "turn_interrupted");
            started.put("requestId", "req-interrupted");
            started.put("messageId", "msg_interrupted");
            f.recorder.append(sessionId, projectId,
                    io.github.grandtheory.moss.domain.SessionEventType.TURN_STARTED,
                    started, "cmd-x", "corr-x");
            SessionRecovery recovery = new SessionRecovery(
                    f.sessions, f.tasks, f.events, f.recorder, f.identity);
            assertThat(recovery.recoverDanglingTurns()).isEqualTo(1);
            assertThat(recovery.recoverDanglingTurns()).isZero();
            Map<String, Object> interrupted = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "turn.ended").stream()
                    .filter(payload -> "INTERRUPTED".equals(payload.get("status")))
                    .findFirst().orElseThrow();
            assertThat(interrupted).containsEntry("turnId", "turn_interrupted")
                    .containsEntry("error", "project agent restarted")
                    .containsEntry("finalText", "");

            // 产物扫描：仅项目 files/ 内普通文件，相对路径；符号链接越界被忽略。
            Path taskFiles = f.location.workspaceRoot()
                    .resolve("tasks").resolve(projectId).resolve("files");
            Files.createDirectories(taskFiles);
            Files.writeString(taskFiles.resolve("report.txt"), "content");
            Path outside = tempDir.resolve("outside-secret.txt");
            Files.writeString(outside, "secret");
            Files.createSymbolicLink(taskFiles.resolve("escape.txt"), outside);
            f.invoke("session.message.append", Map.of("sessionId", sessionId,
                    "message", "artifact", "requestId", "req-artifact"));
            awaitCondition(() -> !ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "artifact.created").isEmpty(), 5000);
            awaitCondition(() -> !ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "turn.ended").isEmpty(), 5000);
            List<Map<String, Object>> artifacts = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "artifact.created");
            assertThat(artifacts).hasSize(1);
            assertThat(artifacts.getFirst()).containsEntry("path", "report.txt");
            assertThat(JsonSupport.toJson(artifacts)).doesNotContain("escape.txt")
                    .doesNotContain(outside.toString());
        }
    }

    private static CommandDispatcher dispatcher(Fixture f, RecordingSender sender) {
        return new CommandDispatcher(SourceRefPolicy.parse("*", null,
                ProjectOperationCatalog.names()), f.operations, sender, Clock.system());
    }

    private static Map<String, Object> frame(String commandId, String operation,
                                             Map<String, Object> args,
                                             String correlationId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "command");
        frame.put("commandId", commandId);
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        frame.put("sourceRef", "main-agent:alice");
        frame.put("operation", operation);
        frame.put("args", args);
        frame.put("headers", Map.of());
        frame.put("connectionId", "conn-1");
        frame.put("epoch", 1L);
        return frame;
    }

    private static String createProject(Fixture f, String title) {
        return (String) cast(f.invoke("project.create",
                Map.of("title", title)).payload()).get("projectId");
    }

    private static String createSession(Fixture f, String projectId, String title) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("projectId", projectId);
        if (title != null) {
            args.put("title", title);
        }
        return (String) cast(f.invoke("session.create", args).payload()).get("sessionId");
    }

    private static int indexOfType(List<Map<String, Object>> frames, String type,
                                   String commandId) {
        for (int i = 0; i < frames.size(); i++) {
            Map<String, Object> frame = frames.get(i);
            if (type.equals(frame.get("type")) && commandId.equals(frame.get("commandId"))) {
                return i;
            }
        }
        return -1;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    private static Map<String, Object> innerResult(Map<String, Object> frame) {
        return cast(frame.get("result"));
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition,
                                       long timeoutMs) throws InterruptedException {
        ProjectAgentTestSupport.awaitCondition(condition, timeoutMs, "condition");
    }
}
