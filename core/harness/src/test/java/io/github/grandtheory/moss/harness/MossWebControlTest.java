package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.harness.fake.FakeDshMain;

/** T2/T3：Moss Web Control 的身份、会话、一轮与取消。 */
class MossWebControlTest {

    private static final String TOKEN = "test-service-token";

    @TempDir
    Path tempDir;

    @Test
    void doesNotLaunderDotDotAfterSymlinkInAbsolutePaths() throws Exception {
        Path workspace = tempDir.resolve("workspace");
        Path outside = tempDir.resolve("outside");
        java.nio.file.Files.createDirectories(workspace);
        java.nio.file.Files.createDirectories(outside);
        java.nio.file.Files.writeString(workspace.resolve("a.txt"), "hello");
        java.nio.file.Files.createSymbolicLink(workspace.resolve("dir-link"), outside);

        String escaping = workspace.resolve("dir-link/../outside/secret.txt").toString();
        String relative = MossWebControl.relativeToWorkspace(escaping, workspace);

        // `..` 和 dir-link 必须原样保留，交给策略按内核语义解析后拒绝。
        assertThat(relative).isEqualTo("dir-link/../outside/secret.txt");
        assertThat(io.github.grandtheory.moss.application.toolguard.WorkspacePathPolicy
                .resolveWithin(workspace, relative)).isEmpty();

        String inside = workspace.resolve("sub/../a.txt").toString();
        String insideRelative = MossWebControl.relativeToWorkspace(inside, workspace);
        assertThat(insideRelative).isEqualTo("sub/../a.txt");
        assertThat(io.github.grandtheory.moss.application.toolguard.WorkspacePathPolicy
                .resolveWithin(workspace, insideRelative)).isPresent();
    }

    private MossAssembly assembly;
    private MossWebControl control;
    private Path guardedWorkspace;
    private Path workbenchWorkspace;
    private final HttpClient http = HttpClient.newHttpClient();

    @AfterEach
    void tearDown() {
        if (control != null) {
            control.close();
        }
        if (assembly != null) {
            assembly.close();
        }
    }

    @Test
    void enterResolvesConfiguredPrincipalAndCurrentSession() throws Exception {
        start("record");

        HttpResponse<String> unauthorized = http.send(
                HttpRequest.newBuilder(URI.create(control.baseUrl() + "/moss/web/enter"))
                        .POST(HttpRequest.BodyPublishers.noBody()).build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(unauthorized.statusCode()).isEqualTo(401);

        HttpResponse<String> entered = post("/moss/web/enter", null);
        assertThat(entered.statusCode()).isEqualTo(200);
        assertThat(entered.body())
                .contains("\"tenantId\":\"t_default\"")
                .contains("\"principalId\":\"")
                .contains("\"sessionId\":\"s_");

        HttpResponse<String> session = get("/moss/web/session");
        assertThat(session.statusCode()).isEqualTo(200);
        String sessionId = control.context().session().sessionId();
        assertThat(session.body()).contains(sessionId);
    }

    @Test
    void promptUsesMossTurnAndReturnsFinalText() throws Exception {
        start("record");
        post("/moss/web/enter", null);

        HttpResponse<String> first = post("/moss/web/prompt", "{\"text\":\"hello moss\"}");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body())
                // NDJSON：事件行先到，结果行最后。
                .contains("\"type\":\"event\"")
                .contains("\"turn/start\"")
                .contains("\"assistant/message\"")
                .contains("\"type\":\"result\"")
                .contains("\"status\":\"FINISHED\"")
                .contains("\"finalText\":\"hello moss\"");

        HttpResponse<String> second = post("/moss/web/prompt", "{\"text\":\"again\"}");
        assertThat(second.statusCode()).isEqualTo(200);
        assertThat(second.body()).contains("\"finalText\":\"again\"");
    }

    @Test
    void newSessionEndsTheOldOneAndReturnsADifferentIdentity() throws Exception {
        start("record");
        post("/moss/web/enter", null);
        String first = control.context().session().sessionId();

        HttpResponse<String> created = post("/moss/web/session/new", null);
        assertThat(created.statusCode()).isEqualTo(200);
        String second = field(created.body(), "sessionId");
        assertThat(second).startsWith("s_").isNotEqualTo(first);
        assertThat(control.context().session().sessionId()).isEqualTo(second);

        HttpResponse<String> next = post("/moss/web/prompt", "{\"text\":\"new session\"}");
        assertThat(next.statusCode()).isEqualTo(200);
        assertThat(next.body()).contains("\"finalText\":\"new session\"");
    }

    @Test
    void busyTurnIsRejectedAndCancelStopsIt() throws Exception {
        start("hang");
        post("/moss/web/enter", null);

        CompletableFuture<HttpResponse<String>> inFlight = http.sendAsync(
                request("/moss/web/prompt", "POST", "{\"text\":\"long\"}"),
                HttpResponse.BodyHandlers.ofString());
        awaitTurns(1);

        HttpResponse<String> busy = post("/moss/web/prompt", "{\"text\":\"busy\"}");
        assertThat(busy.statusCode()).isEqualTo(409);

        HttpResponse<String> cancelled = post("/moss/web/cancel", null);
        assertThat(cancelled.statusCode()).isEqualTo(200);
        assertThat(cancelled.body()).contains("\"cancelled\":true");

        HttpResponse<String> finished = inFlight.get(10, TimeUnit.SECONDS);
        assertThat(finished.statusCode()).isEqualTo(200);
        assertThat(finished.body()).contains("\"status\":\"STOPPED\"");
    }

    @Test
    void runtimeReadyBindsHostWithoutCreatingSession() throws Exception {
        start("record");

        HttpResponse<String> ready = post("/moss/web/runtime/ready",
                "{\"runtimeId\":\"runtime-test\",\"pid\":4711,\"profile\":\"moss-web\"}");
        assertThat(ready.statusCode()).isEqualTo(200);
        assertThat(ready.body())
                .contains("\"accepted\":true")
                .contains("\"runtimeId\":\"runtime-test\"")
                .contains("\"principal\":\"cli/owner\"");
        assertThat(control.context()).isNull();

        HttpResponse<String> health = get("/moss/web/health");
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body())
                .contains("\"runtimeReady\":true")
                .contains("\"runtimeId\":\"runtime-test\"")
                .doesNotContain("\"sessionId\"");
        assertThat(health.body()).contains("\"inFlightTurns\":0");

        assertThat(post("/moss/web/runtime/stopped", null).statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/health").body()).contains("\"runtimeReady\":false");
    }

    @Test
    void runtimeReadyRequiresAnId() throws Exception {
        start("record");

        HttpResponse<String> missing = post("/moss/web/runtime/ready", "{}");
        assertThat(missing.statusCode()).isEqualTo(400);
        assertThat(missing.body()).contains("E_RUNTIME_ID_REQUIRED");
    }

    @Test
    void adoptsDshSessionAndAuthorizesTheSameTurnIdempotently() throws Exception {
        start("record");

        HttpResponse<String> created = post("/moss/web/session/created",
                "{\"sessionId\":\"session-test-1\"}");
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.body())
                .contains("\"accepted\":true")
                .contains("\"sessionId\":\"session-test-1\"")
                .contains("\"workspaceId\":\"ws_");
        assertThat(control.context()).isNull();

        HttpResponse<String> first = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-test-1\",\"turn\":3}");
        HttpResponse<String> again = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-test-1\",\"turn\":3}");
        assertThat(first.statusCode()).isEqualTo(200);
        assertThat(first.body())
                .contains("\"allow\":true")
                .contains("\"turn\":3")
                .contains("\"turnId\":\"t_");
        String turnId = field(first.body(), "turnId");
        assertThat(field(again.body(), "turnId")).isEqualTo(turnId);

        assertThat(post("/moss/web/session/disposed",
                "{\"sessionId\":\"session-test-1\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> denied = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-test-1\",\"turn\":4}");
        assertThat(denied.statusCode()).isEqualTo(200);
        assertThat(denied.body())
                .contains("\"allow\":false")
                .contains("\"reason\":\"E_SESSION_ENDED\"");

        assertThat(post("/moss/web/turn/ended",
                "{\"sessionId\":\"session-test-1\",\"turn\":3,\"status\":\"completed\"}")
                .statusCode()).isEqualTo(200);
    }

    @Test
    void sessionAndTurnEndpointsRequireTheirIdentifiers() throws Exception {
        start("record");

        assertThat(post("/moss/web/session/created", "{}").statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/session/disposed", "{}").statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-test-1\"}").statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/turn/ended", "{}").statusCode()).isEqualTo(400);
    }

    @Test
    void toolGuardAuthorizesAllowedToolAndRecordsTheTurn() throws Exception {
        startGuarded();

        assertThat(post("/moss/web/session/created",
                "{\"sessionId\":\"session-guard-1\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> turn = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-guard-1\",\"turn\":1}");
        assertThat(turn.body()).contains("\"allow\":true");
        String turnId = field(turn.body(), "turnId");

        String readPath = guardedWorkspace.resolve("README.md").toString();
        HttpResponse<String> allowed = post("/moss/web/tool/authorize",
                "{\"sessionId\":\"session-guard-1\",\"toolCallId\":\"call-1\","
                        + "\"tool\":\"read\",\"path\":\"" + readPath.replace("\\", "\\\\")
                        + "\",\"argsDigest\":\"sha256:test\"}");
        assertThat(allowed.statusCode()).isEqualTo(200);
        assertThat(allowed.body()).contains("\"decision\":\"allow\"");
        String authorizationId = field(allowed.body(), "authorizationId");

        // 工作台写工具是 INTERNAL：授权必须按目录风险给，而不是一律 READ。
        HttpResponse<String> writeTool = post("/moss/web/tool/authorize",
                "{\"sessionId\":\"session-guard-1\",\"toolCallId\":\"call-1b\","
                        + "\"tool\":\"task_create\",\"argsDigest\":\"sha256:test\"}");
        assertThat(writeTool.statusCode()).isEqualTo(200);
        assertThat(writeTool.body()).contains("\"decision\":\"allow\"");

        HttpResponse<String> dispatched = post("/moss/web/tool/dispatched",
                "{\"sessionId\":\"session-guard-1\",\"authorizationId\":\"" + authorizationId
                        + "\",\"toolCallId\":\"call-1\"}");
        assertThat(dispatched.body()).contains("\"dispatched\":true");

        HttpResponse<String> denied = post("/moss/web/tool/authorize",
                "{\"sessionId\":\"session-guard-1\",\"toolCallId\":\"call-2\","
                        + "\"tool\":\"bash\",\"argsDigest\":\"sha256:test\"}");
        assertThat(denied.statusCode()).isEqualTo(200);
        assertThat(denied.body())
                .contains("\"decision\":\"deny\"")
                .contains("E_TOOL_NOT_GRANTED");

        assertThat(post("/moss/web/turn/ended",
                "{\"sessionId\":\"session-guard-1\",\"turn\":1,\"status\":\"completed\"}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.webTurns().find(turnId)).get()
                .extracting(io.github.grandtheory.moss.application.audit.WebTurn::status)
                .isEqualTo("COMPLETED");

        HttpResponse<String> afterEnd = post("/moss/web/tool/authorize",
                "{\"sessionId\":\"session-guard-1\",\"toolCallId\":\"call-3\","
                        + "\"tool\":\"read\",\"argsDigest\":\"sha256:test\"}");
        assertThat(afterEnd.body())
                .contains("\"decision\":\"deny\"")
                .contains("E_NO_ACTIVE_TURN");

        assertThat(post("/moss/web/session/disposed",
                "{\"sessionId\":\"session-guard-1\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> deniedTurn = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-guard-1\",\"turn\":2}");
        assertThat(deniedTurn.body())
                .contains("\"allow\":false")
                .contains("E_SESSION_ENDED");
        String deniedTurnId = field(deniedTurn.body(), "turnId");
        assertThat(assembly.webTurns().find(deniedTurnId)).get()
                .extracting(io.github.grandtheory.moss.application.audit.WebTurn::status)
                .isEqualTo("DENIED");
    }

    @Test
    void reAdoptingAnEndedDshSessionRevivesIt() throws Exception {
        start("record");

        assertThat(post("/moss/web/session/created",
                "{\"sessionId\":\"session-revive\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/disposed",
                "{\"sessionId\":\"session-revive\"}").statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/session/created",
                "{\"sessionId\":\"session-revive\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> turn = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-revive\",\"turn\":1}");
        assertThat(turn.body()).contains("\"allow\":true");
    }

    @Test
    void cannotDisposeAnotherPrincipalsAdoptedSession() throws Exception {
        startGuarded();
        PrincipalContext other = assembly.server().resolve(
                "t_default", "cli", "other", "Other");
        assembly.server().adoptSession(other, "session-other");

        HttpResponse<String> denied = post("/moss/web/session/disposed",
                "{\"sessionId\":\"session-other\"}");
        assertThat(denied.statusCode()).isEqualTo(403);
        assertThatCode(() -> assembly.server().requireAdoptedSession(other, "session-other"))
                .doesNotThrowAnyException();
    }

    @Test
    void adoptedSessionCannotMoveToAnotherPrincipal() throws Exception {
        start("record");
        PrincipalContext owner = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        PrincipalContext other = assembly.server().resolve(
                "t_default", "cli", "other", "Other");

        assembly.server().adoptSession(owner, "session-shared");
        assertThatThrownBy(() -> assembly.server().adoptSession(other, "session-shared"))
                .isInstanceOf(TenancyAccessException.class);
    }

    @Test
    void healthReportsStoresAndSession() throws Exception {
        start("record");
        post("/moss/web/enter", null);

        HttpResponse<String> health = get("/moss/web/health");
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body())
                .contains("\"ok\":true")
                .contains(control.context().session().sessionId());
    }

    @Test
    void emptyPromptAndUnknownPathAreRejected() throws Exception {
        start("record");
        post("/moss/web/enter", null);

        assertThat(post("/moss/web/prompt", "{\"text\":\"  \"}").statusCode()).isEqualTo(400);
        assertThat(get("/moss/web/nope").statusCode()).isEqualTo(404);
    }

    @Test
    void workbenchEndpointsCreateTaskAttentionAndWorker() throws Exception {
        startWorkbench();

        HttpResponse<String> main = post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_workbench\"}");
        assertThat(main.statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/session/main").body()).contains("s_main_workbench");

        HttpResponse<String> created = post("/moss/web/tasks",
                "{\"title\":\"竞品分析\",\"goal\":\"对比 5 家\",\"acceptance\":\"一张表\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(taskId).startsWith("t_");

        assertThat(patch("/moss/web/tasks/" + taskId, "{\"status\":\"ARCHIVED\"}").body())
                .contains("\"status\":\"ARCHIVED\"");
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"status\":\"INBOX\"}").body())
                .contains("\"status\":\"INBOX\"");

        HttpResponse<String> list = get("/moss/web/tasks");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains(taskId).contains("竞品分析");

        HttpResponse<String> detail = get("/moss/web/tasks/" + taskId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("\"sessions\":[]");

        HttpResponse<String> attention = post("/moss/web/attention",
                "{\"taskId\":\"" + taskId + "\",\"kind\":\"REVIEW\","
                        + "\"title\":\"等验收\",\"dedupeKey\":\"review:" + taskId + "\"}");
        assertThat(attention.statusCode()).isEqualTo(201);
        String attentionId = field(attention.body(), "attentionId");

        HttpResponse<String> open = get("/moss/web/attention");
        assertThat(open.body()).contains(attentionId).contains("等验收");

        HttpResponse<String> resolved = post(
                "/moss/web/attention/" + attentionId + "/resolve",
                "{\"state\":\"RESOLVED\"}");
        assertThat(resolved.statusCode()).isEqualTo(200);
        assertThat(resolved.body()).contains("\"state\":\"RESOLVED\"");

        HttpResponse<String> reserved = post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_workbench\","
                        + "\"parentSessionId\":\"s_main_workbench\",\"label\":\"定价收集\"}");
        assertThat(reserved.statusCode()).isEqualTo(200);
        assertThat(reserved.body()).contains("\"role\":\"WORKER\"");
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"status\":\"ACTIVE\"");

        HttpResponse<String> withWorker = get("/moss/web/tasks/" + taskId);
        assertThat(withWorker.body()).contains("s_worker_workbench").contains("定价收集");

        assertThat(post("/moss/web/task/spawned",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_workbench\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_main_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{}}").statusCode()).isEqualTo(200);

        // Worker 的 turn/end 收口成 ResultPack；根会话与 entry 不派生。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"三家定价对比完成\"}}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> result = get("/moss/web/results/s_worker_workbench");
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.body()).contains("三家定价对比完成");

        // 正常完成 → REVIEW 待处理；同一会话继续多轮时用 turn 区分去重键。
        HttpResponse<String> review = get("/moss/web/attention");
        assertThat(review.body()).contains("\"kind\":\"REVIEW\"")
                .contains("等待验收").contains("review:s_worker_workbench:1");

        // 中断/超限/阻塞不是完成：不覆盖 ResultPack，开 BLOCKED。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"max-tokens\"},"
                        + "\"lastAssistantMessage\":\"被截断的半句\"}}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> blocked = get("/moss/web/attention");
        assertThat(blocked.body()).contains("\"kind\":\"REVIEW\"")
                .contains("review:s_worker_workbench:1")
                .contains("\"kind\":\"BLOCKED\"")
                .contains("会话超出输出上限").contains("blocked:s_worker_workbench:2");
        HttpResponse<String> stillResult = get("/moss/web/results/s_worker_workbench");
        assertThat(stillResult.body()).contains("三家定价对比完成")
                .doesNotContain("被截断的半句");

        // 完成但没有最终文本也不能静默：开 BLOCKED，不写 ResultPack。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":3,\"reason\":{\"kind\":\"completed\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("会话完成但没有最终文本")
                .contains("blocked:s_worker_workbench:3");

        // 异常结束要给出运行时错误，而不是模型的畸形最后一段文本。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":4,\"reason\":{\"kind\":\"error\","
                        + "\"error\":{\"code\":\"UNKNOWN\","
                        + "\"message\":\"format v4 tool/result at seq 403 requires toolCallId\"}},"
                        + "\"lastAssistantMessage\":\"<tool_call><function=b=bash\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("blocked:s_worker_workbench:4")
                .contains("\"reason\":\"error\"")
                .contains("\"errorCode\":\"UNKNOWN\"")
                .contains("format v4 tool/result at seq 403")
                .doesNotContain("<tool_call>");

        // 兼容旧的 reason.message 形状。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":5,\"reason\":{\"kind\":\"error\","
                        + "\"message\":\"legacy runtime failure\"},"
                        + "\"lastAssistantMessage\":\"<tool_call>\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("blocked:s_worker_workbench:5")
                .contains("legacy runtime failure");

        // 只有 error.code 时也不能回落到畸形文本。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":6,\"reason\":{\"kind\":\"error\","
                        + "\"error\":{\"code\":\"UNKNOWN\"}},"
                        + "\"lastAssistantMessage\":\"<tool_call>\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("blocked:s_worker_workbench:6")
                .contains("运行时错误：UNKNOWN");

    }

    @Test
    void workbenchScopesWritesToMainSessionAndCoversEntryResultsAndStatus() throws Exception {
        startWorkbench();

        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_scope\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_entry_scope\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/session/entry").body()).contains("s_entry_scope");

        // entry Worker 不是 MainSession：写工具与 APPROVAL 都被拒。
        assertThat(post("/moss/web/tasks",
                "{\"title\":\"x\",\"actorSessionId\":\"s_entry_scope\"}").statusCode()).isEqualTo(403);
        HttpResponse<String> created = post("/moss/web/tasks",
                "{\"title\":\"竞品分析\",\"goal\":\"对比 5 家\",\"actorSessionId\":\"s_main_scope\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"goal\":\"\",\"actorSessionId\":\"s_entry_scope\"}").statusCode()).isEqualTo(403);
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"status\":\"DONE\"}").statusCode())
                .isEqualTo(409);
        // 显式空串清空目标；空 PATCH 不再写 TASK_UPDATED。
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"goal\":\"\",\"actorSessionId\":\"s_main_scope\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).doesNotContain("对比 5 家");

        assertThat(post("/moss/web/attention",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_entry_scope\","
                        + "\"kind\":\"APPROVAL\",\"title\":\"批\"}").statusCode()).isEqualTo(403);

        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_scope\","
                        + "\"parentSessionId\":\"s_main_scope\",\"label\":\"定价\"}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"status\":\"ACTIVE\"");

        // BLOCKED 把 ACTIVE 的项目置 WAITING。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_scope\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"max-tokens\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"status\":\"WAITING\"");

        // Worker 主动提交的结构化产物在没有可扫描文件时不被自动派生清空。
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_scope\","
                        + "\"summary\":\"手工提交\",\"artifacts\":[\"submitted.md\"]}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_scope\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"完成\"}}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/results/s_worker_scope").body())
                .contains("submitted.md").contains("完成");

        // files/ 有可扫描产物时以扫描结果为准。
        Path files = workbenchWorkspace.resolve("tasks").resolve(taskId).resolve("files");
        java.nio.file.Files.createDirectories(files);
        java.nio.file.Files.writeString(files.resolve("report.md"), "x");
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_scope\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":3,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"完成\"}}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/results/s_worker_scope").body())
                .contains("report.md").doesNotContain("submitted.md");

        // 留一条 OPEN APPROVAL：它不应阻塞 REVIEW 收口，且 DONE 时自动 CANCELLED。
        assertThat(post("/moss/web/attention",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_main_scope\","
                        + "\"kind\":\"APPROVAL\",\"title\":\"待批\"}")
                .statusCode()).isEqualTo(201);

        // 处理掉其他 OPEN 项后，最后一条 REVIEW 解决把项目置 DONE。
        String attention = get("/moss/web/attention").body();
        assertThat(post("/moss/web/attention/" + attentionIdOf(attention, "BLOCKED") + "/resolve",
                "{\"state\":\"RESOLVED\"}").statusCode()).isEqualTo(200);
        for (int i = 0; i < 2; i++) {
            String open = get("/moss/web/attention").body();
            assertThat(open).contains("\"kind\":\"REVIEW\"");
            assertThat(post("/moss/web/attention/" + attentionIdOf(open, "REVIEW") + "/resolve",
                    "{\"state\":\"RESOLVED\"}").statusCode()).isEqualTo(200);
        }
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"status\":\"DONE\"");
        assertThat(get("/moss/web/attention").body()).doesNotContain("待批");

        // 已 DONE 的项目不能再预留 Worker。
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_late_worker\","
                        + "\"parentSessionId\":\"s_main_scope\",\"label\":\"迟到\"}")
                .statusCode()).isEqualTo(409);
    }

    @Test
    void humanCreatesProjectWorkerWithoutApprovalAndFeedsResultPack() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_human\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"渠道复盘\",\"goal\":\"找出掉量原因\","
                        + "\"actorSessionId\":\"s_main_human\"}").body(), "taskId");

        String taskBody = get("/moss/web/tasks/" + taskId).body();
        String cwd = field(taskBody, "cwd");
        assertThat(cwd).endsWith("tasks/" + taskId);

        // cwd 不对：拒绝，不登记 Worker。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_bad_cwd\","
                        + "\"cwd\":\"/tmp/elsewhere\"}").statusCode()).isEqualTo(400);

        HttpResponse<String> linked = post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_human_worker\","
                        + "\"cwd\":\"" + cwd + "\"}");
        assertThat(linked.statusCode()).isEqualTo(200);
        assertThat(linked.body())
                .contains("\"role\":\"WORKER\"")
                .contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"parentSessionId\":\"s_main_human\"")
                .contains("\"subagentLabel\":null");
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"status\":\"ACTIVE\"");

        // 审计：人创建写 WORKER_CREATED，actor=HUMAN；没有 APPROVAL。
        var events = assembly.workbenchEventService()
                .listAfter("s_human_worker", 0, 20);
        assertThat(events).anyMatch(event -> event.type() == SessionEventType.WORKER_CREATED
                && event.payload().contains("\"actor\":\"HUMAN\"")
                && event.payload().contains(taskId)
                && event.payload().contains("\"sessionId\":\"s_human_worker\"")
                && event.payload().contains("\"cwd\":"));
        assertThat(assembly.workbenchEventService().listAfter("task-" + taskId, 0, 50))
                .anyMatch(event -> event.type() == SessionEventType.TASK_UPDATED);
        assertThat(get("/moss/web/attention").body()).doesNotContain("APPROVAL");

        // 人创建的 Worker 同样参与 ResultPack / REVIEW。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_human_worker\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"掉量来自素材疲劳\"}}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/results/s_human_worker").body())
                .contains("掉量来自素材疲劳");
        assertThat(get("/moss/web/attention").body())
                .contains("\"kind\":\"REVIEW\"")
                .contains("s_human_worker");

        // 重复链接不重复写 WORKER_CREATED（此时项目仍是 ACTIVE）。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_human_worker\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.workbenchEventService()
                .listAfter("s_human_worker", 0, 50).stream()
                .filter(event -> event.type() == SessionEventType.WORKER_CREATED)
                .count()).isEqualTo(1);

        // 中断同样开 BLOCKED；entry 会话（无 taskId）不派生。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_human_worker\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"interrupted\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("\"kind\":\"BLOCKED\"")
                .contains("blocked:s_human_worker:2");
        // WAITING 项目不再接受新 Worker。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_waiting\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(409);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_plain_entry\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_plain_entry\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"entry\"}}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/results/s_plain_entry").statusCode()).isEqualTo(404);

        // 链接失败清理：只结束未归属 Task 的会话；已归属的拒绝。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_blank_entry\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/session/discard",
                "{\"sessionId\":\"s_blank_entry\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/session/entry").body()).doesNotContain("s_blank_entry");
        assertThat(post("/moss/web/task/session/discard",
                "{\"sessionId\":\"s_human_worker\"}").statusCode()).isEqualTo(409);

        // discard 早于 session/created 时留墓碑；迟到的采纳不会变成收件箱里的半成品。
        assertThat(post("/moss/web/task/session/discard",
                "{\"sessionId\":\"s_late_entry\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_late_entry\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/session/entry").body()).doesNotContain("s_late_entry");
    }

    @Test
    void humanWorkerCreationRequiresMainAndActiveTask() throws Exception {
        startWorkbench();
        // 没有 MAIN 时不能登记 Worker。
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"没有主会话\"}").body(), "taskId");
        String cwd = field(get("/moss/web/tasks/" + taskId).body(), "cwd");
        // 不存在 / 伪造 taskId：404。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"t_missing\",\"sessionId\":\"s_forged\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(404);
        HttpResponse<String> noMain = post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_no_main\","
                        + "\"cwd\":\"" + cwd + "\"}");
        assertThat(noMain.statusCode()).isEqualTo(409);
        assertThat(noMain.body()).contains("E_NO_MAIN_SESSION");
        // 同一会话重试被墓碑拒绝，不能把已放弃的会话重新挂回项目。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_no_main\","
                        + "\"cwd\":\"" + cwd + "\"}").body()).contains("E_SESSION_DISCARDED");
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"sessions\":[]");

        // session/created 抢先采纳、把这条空白会话升成 MAIN：链接必须拒绝。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_first_main\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> becameMain = post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_first_main\","
                        + "\"cwd\":\"" + cwd + "\"}");
        assertThat(becameMain.statusCode()).isEqualTo(409);
        assertThat(becameMain.body()).contains("E_SESSION_BECAME_MAIN");

        // 已完成项目拒绝（同一状态分支）。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_human\"}").statusCode()).isEqualTo(200);
        String doneTask = field(post("/moss/web/tasks",
                "{\"title\":\"已完成\",\"actorSessionId\":\"s_main_human\"}").body(), "taskId");
        assertThat(patch("/moss/web/tasks/" + doneTask,
                "{\"status\":\"ACTIVE\"}").statusCode()).isEqualTo(200);
        assertThat(patch("/moss/web/tasks/" + doneTask,
                "{\"status\":\"DONE\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + doneTask + "\",\"sessionId\":\"s_done\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(409);

        // 归档项目拒绝。
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"status\":\"ARCHIVED\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_archived\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(409);
    }

    @Test
    void linkCannotTouchAnotherPrincipalsSession() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_owner_main\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"owner\",\"actorSessionId\":\"s_owner_main\"}").body(), "taskId");
        String cwd = field(get("/moss/web/tasks/" + taskId).body(), "cwd");

        PrincipalContext other = assembly.server().resolve(
                "t_default", "cli", "other", "Other");
        assembly.server().adoptSession(other, "s_other_main");
        assertThat(assembly.sessionService().find("s_other_main").orElseThrow().role())
                .isEqualTo(SessionRole.MAIN);

        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_other_main\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(404);

        Session untouched = assembly.sessionService().find("s_other_main").orElseThrow();
        assertThat(untouched.role()).isEqualTo(SessionRole.MAIN);
        assertThat(untouched.status()).isEqualTo(SessionStatus.ACTIVE);
    }

    /** 从 attention 列表 JSON 里取指定 kind 的 attentionId。 */
    private static String attentionIdOf(String json, String kind) {
        int kindAt = json.indexOf("\"kind\":\"" + kind + "\"");
        assertThat(kindAt).isGreaterThanOrEqualTo(0);
        String marker = "\"attentionId\":\"";
        int start = json.lastIndexOf(marker, kindAt);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int from = start + marker.length();
        return json.substring(from, json.indexOf('"', from));
    }

    private void startWorkbench() throws IOException {
        assembly = assembly("record");
        assembly.server().start();
        control = new MossWebControl(assembly.server(), "t_default", "cli", "owner", "Owner",
                TOKEN, null, null, assembly.webTurns(), assembly.taskService(),
                assembly.attentionService(), assembly.resultPackService(),
                assembly.workbenchEventService(), assembly.sessionService());
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        workbenchWorkspace = assembly.provisionWorkspace(identity).workspaceRoot();
        control.bind(identity, workbenchWorkspace);
        control.start();
    }

    private void start(String scenario) throws IOException {
        assembly = assembly(scenario);
        assembly.server().start();
        control = new MossWebControl(assembly.server(), "t_default", "cli", "owner", "Owner", TOKEN);
        control.start();
    }

    private void startGuarded() throws IOException {
        assembly = assembly("record");
        assembly.server().start();
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        guardedWorkspace = assembly.provisionWorkspace(identity).workspaceRoot();
        assembly.grantWebTools("t_default", identity.principal().principalId(),
                List.of("read", "task_create"));
        control = new MossWebControl(assembly.server(), "t_default", "cli", "owner", "Owner",
                TOKEN, assembly.toolGuardService(), assembly.turnLedger(), assembly.webTurns());
        control.bind(identity, guardedWorkspace);
        control.start();
    }

    private MossAssembly assembly(String scenario) {
        Path storage = tempDir.resolve("storage").toAbsolutePath();
        Path dshBase = tempDir.resolve("dsh-base").toAbsolutePath();
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(),
                "-cp", System.getProperty("java.class.path"),
                FakeDshMain.class.getName(), scenario);
        DshSettings dsh = new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                dshBase, "XIAOMI_API_KEY",
                Duration.ofSeconds(5), Duration.ofSeconds(2), command);
        MossConfig config = new MossConfig(
                "t_default", "Default", "cli", "owner", null,
                storage, false, dsh, null,
                Duration.ofMinutes(1), Duration.ofSeconds(1),
                Duration.ofSeconds(2), Duration.ofSeconds(1),
                ToolGuardSettings.disabled());
        return MossAssembly.open(config);
    }

    private HttpResponse<String> get(String path) throws IOException, InterruptedException {
        return http.send(request(path, "GET", null), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> post(String path, String body) throws IOException, InterruptedException {
        return http.send(request(path, "POST", body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> patch(String path, String body)
            throws IOException, InterruptedException {
        return http.send(request(path, "PATCH", body), HttpResponse.BodyHandlers.ofString());
    }

    private HttpRequest request(String path, String method, String body) {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(control.baseUrl() + path))
                .timeout(Duration.ofSeconds(30))
                .header("Authorization", "Bearer " + TOKEN)
                .header("Content-Type", "application/json")
                .method(method, body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        return builder.build();
    }

    private void awaitTurns(int turns) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline
                && assembly.server().health().inFlightTurns() != turns) {
            Thread.sleep(20);
        }
        assertThat(assembly.server().health().inFlightTurns()).isEqualTo(turns);
    }

    private static String field(String json, String name) {
        String marker = "\"" + name + "\":\"";
        int start = json.indexOf(marker);
        assertThat(start).isGreaterThanOrEqualTo(0);
        int from = start + marker.length();
        return json.substring(from, json.indexOf('"', from));
    }
}
