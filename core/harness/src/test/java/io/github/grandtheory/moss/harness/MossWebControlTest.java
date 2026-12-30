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
import java.util.Map;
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
        Session dormant = assembly.sessionService().find("session-test-1").orElseThrow();
        assertThat(dormant.status()).isEqualTo(SessionStatus.DORMANT);
        assertThat(dormant.resumable()).isTrue();
        // DORMANT 仍可续：Host 侧 disposedRoots 阻止恢复前跑 turn；Control 的
        // 可续判定不再把它当成 ENDED。
        HttpResponse<String> resumedTurn = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-test-1\",\"turn\":4}");
        assertThat(resumedTurn.statusCode()).isEqualTo(200);
        assertThat(resumedTurn.body()).contains("\"allow\":true");

        assertThat(post("/moss/web/turn/ended",
                "{\"sessionId\":\"session-test-1\",\"turn\":3,\"status\":\"completed\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/turn/ended",
                "{\"sessionId\":\"session-test-1\",\"turn\":4,\"status\":\"completed\"}")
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
        // Host dispose 只转为可续的 DORMANT；真正的终态才拒绝后续轮次。
        assembly.sessionService().end("session-guard-1");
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
    void reAdoptingADormantDshSessionRevivesIt() throws Exception {
        start("record");

        assertThat(post("/moss/web/session/created",
                "{\"sessionId\":\"session-revive\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/disposed",
                "{\"sessionId\":\"session-revive\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.sessionService().find("session-revive").orElseThrow().status())
                .isEqualTo(SessionStatus.DORMANT);

        assertThat(post("/moss/web/session/created",
                "{\"sessionId\":\"session-revive\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.sessionService().find("session-revive").orElseThrow().status())
                .isEqualTo(SessionStatus.ACTIVE);
        HttpResponse<String> turn = post("/moss/web/turn/authorize",
                "{\"sessionId\":\"session-revive\",\"turn\":2}");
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

        // 创建同意只能由 MainSession 发起；未归属会话不能开 APPROVAL。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_entry_approval\"}").statusCode()).isEqualTo(409);
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\",\"title\":\"越权\","
                        + "\"refs\":{\"sessionId\":\"s_entry_approval\"}}")
                .statusCode()).isEqualTo(403);

        HttpResponse<String> created = post("/moss/web/tasks",
                "{\"title\":\"竞品分析\",\"description\":\"对比 5 家\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(taskId).startsWith("t_");
        assertThat(created.body()).contains("\"archived\":false").doesNotContain("\"status\":");

        assertThat(patch("/moss/web/tasks/" + taskId, "{\"archived\":true}").body())
                .contains("\"archived\":true");
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"archived\":false}").body())
                .contains("\"archived\":false");
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"status\":\"DONE\"}").statusCode())
                .isEqualTo(400);

        HttpResponse<String> list = get("/moss/web/tasks");
        assertThat(list.statusCode()).isEqualTo(200);
        assertThat(list.body()).contains(taskId).contains("竞品分析");
        assertThat(get("/moss/web/tasks?archived=hide").body()).contains(taskId);
        assertThat(get("/moss/web/tasks?archived=nope").statusCode()).isEqualTo(400);

        HttpResponse<String> detail = get("/moss/web/tasks/" + taskId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("\"sessions\":[]");

        HttpResponse<String> attention = post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\","
                        + "\"title\":\"等审批\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_main_workbench\"},"
                        + "\"dedupeKey\":\"approval:" + taskId + "\"}");
        assertThat(attention.statusCode()).isEqualTo(201);
        String attentionId = field(attention.body(), "attentionId");
        assertThat(attention.body()).contains("\"producer\":\"moss.approval\"")
                .contains("\"dismissible\":true")
                .contains("\"refs\":{\"taskId\":\"" + taskId + "\"");

        HttpResponse<String> deduped = post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\","
                        + "\"title\":\"等审批\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_main_workbench\"},"
                        + "\"dedupeKey\":\"approval:" + taskId + "\"}");
        assertThat(deduped.statusCode()).isEqualTo(200);
        assertThat(field(deduped.body(), "attentionId")).isEqualTo(attentionId);

        HttpResponse<String> open = get("/moss/web/attention");
        assertThat(open.body()).contains(attentionId).contains("等审批");
        assertThat(get("/moss/web/attention?producer=moss.approval&kind=APPROVAL&taskId="
                + taskId + "&sessionId=s_main_workbench&limit=1").body())
                .contains(attentionId);
        assertThat(get("/moss/web/attention?producer=acme.review").body())
                .doesNotContain(attentionId);

        assertThat(post("/moss/web/attention/" + attentionId + "/transition",
                "{\"to\":\"OPEN\"}").statusCode()).isEqualTo(400);
        HttpResponse<String> resolved = post(
                "/moss/web/attention/" + attentionId + "/transition",
                "{\"to\":\"RESOLVED\",\"by\":\"user\"}");
        assertThat(resolved.statusCode()).isEqualTo(200);
        assertThat(resolved.body()).contains("\"state\":\"RESOLVED\"");
        assertThat(post("/moss/web/attention/" + attentionId + "/transition",
                "{\"to\":\"CANCELLED\"}").statusCode()).isEqualTo(409);
        assertThat(get("/moss/web/attention").body()).doesNotContain(attentionId);

        String policyBody = get("/moss/web/attention/policies").body();
        assertThat(policyBody.split("\"producer\":", -1)).hasSize(5);
        assertThat(policyBody)
                .contains("\"producer\":\"moss.approval\"")
                .contains("\"kind\":\"APPROVAL\"")
                .contains("\"producer\":\"moss.tools\"")
                .contains("\"kind\":\"ASK_QUESTION\"")
                .contains("\"kind\":\"TOOL_APPROVAL\"")
                .contains("\"producer\":\"moss.core.events\"")
                .contains("\"kind\":\"TURN_ERROR\"")
                .doesNotContain("TURN_COMPLETED");

        // 原生提问与工具审批默认开启。
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"ASK_QUESTION\","
                        + "\"title\":\"请确认\",\"refs\":{\"taskId\":\"" + taskId + "\"}}")
                .statusCode()).isEqualTo(201);
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"TOOL_APPROVAL\","
                        + "\"title\":\"请授权\",\"refs\":{\"taskId\":\"" + taskId + "\"}}")
                .statusCode()).isEqualTo(201);

        // 旧 /resolve 别名仍可用。
        String legacyId = field(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\","
                        + "\"title\":\"旧别名\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_main_workbench\"}}").body(),
                "attentionId");
        assertThat(post("/moss/web/attention/" + legacyId + "/resolve",
                "{\"state\":\"CANCELLED\"}").body()).contains("\"state\":\"CANCELLED\"");

        // 策略未开启的 producer 返回 403。
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"acme.review\",\"kind\":\"REVIEW\",\"title\":\"x\"}")
                .statusCode()).isEqualTo(403);
        // 信封类型与时间格式错误返回 400，而不是 500。
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\",\"title\":\"x\","
                        + "\"expiresAt\":\"tomorrow\"}").statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\",\"title\":\"x\","
                        + "\"dismissible\":\"yes\"}").statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\",\"title\":\"x\","
                        + "\"payload\":[]}").statusCode()).isEqualTo(400);

        HttpResponse<String> reserved = post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_workbench\","
                        + "\"parentSessionId\":\"s_main_workbench\",\"label\":\"定价收集\"}");
        assertThat(reserved.statusCode()).isEqualTo(200);
        assertThat(reserved.body()).contains("\"role\":\"WORKER\"");

        HttpResponse<String> withWorker = get("/moss/web/tasks/" + taskId);
        assertThat(withWorker.body()).contains("s_worker_workbench").contains("定价收集");

        assertThat(post("/moss/web/task/spawned",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_workbench\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_main_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{}}").statusCode()).isEqualTo(200);

        // Worker 的 turn/end 收口成 ResultPack；完成轮次不进 inbox。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"三家定价对比完成\"}}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> result = get("/moss/web/results/s_worker_workbench");
        assertThat(result.statusCode()).isEqualTo(200);
        assertThat(result.body()).contains("三家定价对比完成");
        assertThat(get("/moss/web/attention").body())
                .doesNotContain("TURN_COMPLETED").doesNotContain("会话完成");

        // 异常结束在 TURN_ERROR 关闭时静默；ResultPack 不被覆盖。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"max-tokens\"},"
                        + "\"lastAssistantMessage\":\"被截断的半句\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body()).doesNotContain("TURN_ERROR");
        assertThat(get("/moss/web/results/s_worker_workbench").body())
                .contains("三家定价对比完成").doesNotContain("被截断的半句");

        // 打开 TURN_ERROR 后，异常轮次才投递。
        assertThat(put("/moss/web/attention/policies",
                "{\"policies\":[{\"producer\":\"moss.core.events\","
                        + "\"kind\":\"TURN_ERROR\",\"enabled\":true}]}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":3,\"reason\":{\"kind\":\"max-tokens\"},"
                        + "\"lastAssistantMessage\":\"第三轮异常\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("\"kind\":\"TURN_ERROR\"")
                .contains("会话异常结束")
                .contains("turn:s_worker_workbench:3");

        // 正常完成仍然不进 inbox，只更新 ResultPack。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":4,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"第四轮完成\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .doesNotContain("TURN_COMPLETED").doesNotContain("会话完成");
        assertThat(get("/moss/web/results/s_worker_workbench").body())
                .contains("第四轮完成");

        // 关闭 TURN_ERROR 后，新的异常轮次不再投递。
        assertThat(put("/moss/web/attention/policies",
                "{\"policies\":[{\"producer\":\"moss.core.events\","
                        + "\"kind\":\"TURN_ERROR\",\"enabled\":false}]}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_workbench\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":5,\"reason\":{\"kind\":\"max-tokens\"},"
                        + "\"lastAssistantMessage\":\"第五轮异常\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .doesNotContain("turn:s_worker_workbench:5");
    }

    /** v20：直接子级只读端点只返回 ledger 里 parentSessionId = 调用者的 worker。 */
    @Test
    void sessionChildrenListsOnlyDirectLedgerChildren() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_children\"}").statusCode()).isEqualTo(200);

        String taskA = field(post("/moss/web/tasks", "{\"title\":\"项目 A\"}").body(), "taskId");
        String taskB = field(post("/moss/web/tasks", "{\"title\":\"项目 B\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskA + "\",\"sessionId\":\"s_child_a\","
                        + "\"parentSessionId\":\"s_main_children\",\"label\":\"A\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskB + "\",\"sessionId\":\"s_child_b\","
                        + "\"parentSessionId\":\"s_main_children\",\"label\":\"B\"}")
                .statusCode()).isEqualTo(200);

        HttpResponse<String> mainChildren = get(
                "/moss/web/session/s_main_children/children");
        assertThat(mainChildren.statusCode()).isEqualTo(200);
        assertThat(mainChildren.body())
                .contains("s_child_a").contains("s_child_b")
                .contains("项目 A").contains("项目 B")
                .contains("\"parentSessionId\":\"s_main_children\"")
                .doesNotContain("s_main_children\",\"role\":\"MAIN\"");

        HttpResponse<String> workerChildren = get("/moss/web/session/s_child_a/children");
        assertThat(workerChildren.statusCode()).isEqualTo(200);
        assertThat(workerChildren.body()).isEqualTo("{\"children\":[]}");

        assertThat(get("/moss/web/session/s_unknown/children").statusCode()).isEqualTo(404);
        // requireMethod 在本 Control 里统一映射成 400 E_BAD_REQUEST。
        assertThat(post("/moss/web/session/s_main_children/children", "{}").statusCode())
                .isEqualTo(400);
    }

    @Test
    void workbenchScopesWritesToMainSessionAndCoversUnassignedResultsAndArchive()
            throws Exception {
        startWorkbench();

        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_scope\"}").statusCode()).isEqualTo(200);
        // 已有 MAIN 后的空白 root 不落 ledger，只返回 pending。
        HttpResponse<String> pending = post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_entry_scope\"}");
        assertThat(pending.statusCode()).isEqualTo(409);
        assertThat(pending.body()).contains("E_SESSION_UNASSIGNED");

        // 未归属会话不是 MainSession：写工具被拒。
        assertThat(post("/moss/web/tasks",
                "{\"title\":\"x\",\"actorSessionId\":\"s_entry_scope\"}").statusCode()).isEqualTo(403);
        HttpResponse<String> created = post("/moss/web/tasks",
                "{\"title\":\"竞品分析\",\"description\":\"对比 5 家\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"description\":\"\",\"actorSessionId\":\"s_entry_scope\"}").statusCode())
                .isEqualTo(403);
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"status\":\"DONE\"}").statusCode())
                .isEqualTo(400);
        // 显式空串清空描述；空 PATCH 不再写 TASK_UPDATED。
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"description\":\"\",\"actorSessionId\":\"s_main_scope\"}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).doesNotContain("对比 5 家");

        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_scope\","
                        + "\"parentSessionId\":\"s_main_scope\",\"label\":\"定价\"}")
                .statusCode()).isEqualTo(200);

        // 中断不再改项目状态，也不再自动产生待处理。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_scope\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"max-tokens\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"archived\":false");
        assertThat(get("/moss/web/attention").body()).doesNotContain(taskId);

        // Worker 主动提交的结构化产物在没有可扫描文件时不被自动派生清空。
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_scope\","
                        + "\"actorSessionId\":\"s_worker_scope\","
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

        // 留一条 OPEN APPROVAL 与一条插件事项；归档项目时都自动取消。
        String approvalId = field(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\","
                        + "\"title\":\"待批\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_main_scope\"}}").body(),
                "attentionId");
        String pluginId = field(post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"ASK_QUESTION\","
                        + "\"title\":\"待答\",\"refs\":{\"taskId\":\"" + taskId + "\"}}").body(),
                "attentionId");
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"archived\":true}").body())
                .contains("\"archived\":true");
        String all = get("/moss/web/attention?state=all").body();
        assertThat(all)
                .contains("\"attentionId\":\"" + approvalId + "\"")
                .contains("\"attentionId\":\"" + pluginId + "\"");
        assertThat(all.split("\"state\":\"CANCELLED\"", -1).length - 1).isEqualTo(2);
        assertThat(get("/moss/web/tasks?archived=only").body()).contains(taskId);
        // 归档后历史会话与结果仍可读。
        assertThat(get("/moss/web/results/s_worker_scope").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("s_worker_scope");

        // 已归档的项目不能再预留 Worker，也不能改内容。
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_late_worker\","
                        + "\"parentSessionId\":\"s_main_scope\",\"label\":\"迟到\"}")
                .statusCode()).isEqualTo(409);
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"title\":\"x\"}").statusCode())
                .isEqualTo(409);

        // 取消归档后可继续使用。
        assertThat(patch("/moss/web/tasks/" + taskId, "{\"archived\":false}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/tasks?archived=hide").body()).contains(taskId);
    }

    @Test
    void taskDescriptionReplacesGoalAndAcceptance() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_desc\"}").statusCode()).isEqualTo(200);

        // 只给名称即可建项目；列表只给描述预览，不返回完整提示词。
        HttpResponse<String> created = post("/moss/web/tasks",
                "{\"title\":\"只有名称\"}");
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(created.body()).contains("\"description\":null");
        assertThat(get("/moss/web/tasks?archived=all").body())
                .contains("\"descriptionPreview\":null")
                .doesNotContain("\"instructions\"");

        // 缺名称被拒绝。
        assertThat(post("/moss/web/tasks",
                "{\"description\":\"没有名称\"}").body())
                .contains("E_TITLE_REQUIRED");

        // 旧字段被明确拒绝，不静默丢弃。
        assertThat(post("/moss/web/tasks",
                "{\"title\":\"旧字段\",\"goal\":\"g\"}")
                .statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/tasks",
                "{\"title\":\"旧字段\",\"acceptance\":\"a\"}")
                .body()).contains("E_TASK_FIELD");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"acceptance\":\"a\",\"actorSessionId\":\"s_main_desc\"}").body())
                .contains("E_TASK_FIELD");

        // 8000 通过，8001 拒绝。
        String longDescription = "x".repeat(8000);
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"description\":\"" + longDescription + "\","
                        + "\"actorSessionId\":\"s_main_desc\"}").statusCode()).isEqualTo(200);
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"description\":\"" + longDescription + "x\","
                        + "\"actorSessionId\":\"s_main_desc\"}").body())
                .contains("E_TASK_DESCRIPTION");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"instructions\":\"" + longDescription + "x\","
                        + "\"actorSessionId\":\"s_main_desc\"}").body())
                .contains("E_TASK_INSTRUCTIONS");
    }

    @Test
    void overviewDispatchContextStopAndArchiveGuard() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_dispatch\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"竞品分析\",\"description\":\"比较三家定价\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_dispatch\","
                        + "\"parentSessionId\":\"s_main_dispatch\",\"label\":\"定价收集\"}")
                .statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_dispatch\","
                        + "\"actorSessionId\":\"s_worker_dispatch\","
                        + "\"summary\":\"完成两部分\","
                        + "\"openQuestions\":[\"官方价格页待补\"],"
                        + "\"nextSteps\":[\"补价格页\"]}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_dispatch\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"还差官方价格页\"}}").statusCode())
                .isEqualTo(200);

        // 摘要：项目 + 会话 + 最新结果 + 待输入状态。
        HttpResponse<String> overview = get(
                "/moss/web/overview?actorSessionId=s_main_dispatch&sessions=3");
        assertThat(overview.statusCode()).isEqualTo(200);
        assertThat(overview.body())
                .contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"descriptionPreview\":\"比较三家定价\"")
                .contains("\"label\":\"定价收集\"")
                .contains("\"routingState\":\"WAITING_INPUT\"")
                .contains("\"summary\":\"还差官方价格页\"")
                .contains("官方价格页待补")
                .contains("\"lastAssistantMessage\":\"还差官方价格页\"");

        // 归属上下文：归档/结束/进行中三种事实都由 Control 判定。
        HttpResponse<String> context = get(
                "/moss/web/session/s_worker_dispatch/dispatch-context"
                        + "?actorSessionId=s_main_dispatch&taskId=" + taskId);
        assertThat(context.statusCode()).isEqualTo(200);
        assertThat(context.body())
                .contains("\"taskTitle\":\"竞品分析\"")
                .contains("\"label\":\"定价收集\"")
                .contains("\"status\":\"ACTIVE\"")
                .contains("\"running\":false")
                .contains("\"archived\":false");
        assertThat(get("/moss/web/session/s_worker_dispatch/dispatch-context"
                + "?actorSessionId=s_main_dispatch&taskId=missing").body())
                .contains("E_TASK_SESSION_MISMATCH");

        // 跨 Principal 的 MAIN 看不到摘要，也不能写。
        PrincipalContext other = assembly.server().resolve(
                "t_default", "cli", "other", "Other");
        assembly.server().adoptSession(other, "s_other_dispatch");
        assertThat(get("/moss/web/overview?actorSessionId=s_other_dispatch").statusCode())
                .isEqualTo(403);

        // 一轮在途时：running=true、摘要为 RUNNING、归档被拒。
        assertThat(post("/moss/web/turn/authorize",
                "{\"sessionId\":\"s_worker_dispatch\",\"turn\":2}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_dispatch").body())
                .contains("\"running\":true")
                .contains("\"routingState\":\"RUNNING\"");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true,\"actorSessionId\":\"s_main_dispatch\"}").body())
                .contains("E_TASK_BUSY");

        // stop 只停 Runtime，不结束 Session；响应如实给出 stopped。
        HttpResponse<String> stopped = post("/moss/web/session/s_worker_dispatch/stop",
                "{\"actorSessionId\":\"s_main_dispatch\",\"taskId\":\"" + taskId + "\","
                        + "\"stopped\":true}");
        assertThat(stopped.statusCode()).isEqualTo(200);
        assertThat(stopped.body()).contains("\"stopped\":");
        // 停止成功同时清掉在途登记，不依赖 turn/ended 一定到达。
        assertThat(assembly.turnLedger().current("s_worker_dispatch")).isEmpty();
        assertThat(get("/moss/web/session/s_worker_dispatch/dispatch-context"
                + "?actorSessionId=s_main_dispatch").body())
                .contains("\"status\":\"ACTIVE\"");
        assertThat(assembly.workbenchEventService().latestOfType(
                "s_worker_dispatch", SessionEventType.SESSION_CONTINUE_REJECTED)
                .map(event -> event.payload()).orElse(""))
                .contains("user-correction")
                .contains("\"stopped\":true");

        assertThat(post("/moss/web/turn/ended",
                "{\"sessionId\":\"s_worker_dispatch\",\"turn\":2,\"status\":\"ENDED\"}")
                .statusCode()).isEqualTo(200);
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true,\"actorSessionId\":\"s_main_dispatch\"}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/session/s_worker_dispatch/dispatch-context"
                + "?actorSessionId=s_main_dispatch").body())
                .contains("\"archived\":true");
        // 归档项目不再接受停止请求，Control 与插件的前置判定一致。
        HttpResponse<String> stopArchived = post("/moss/web/session/s_worker_dispatch/stop",
                "{\"actorSessionId\":\"s_main_dispatch\",\"taskId\":\"" + taskId + "\"}");
        assertThat(stopArchived.statusCode()).isEqualTo(409);
        assertThat(stopArchived.body()).contains("E_TASK_ARCHIVED");
    }

    @Test
    void workerLabelFallsBackToTitleWhenSubagentLabelMissing() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_label\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"标题兜底项目\"}").body(), "taskId");
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        Session main = assembly.sessionService().findMain(
                "t_default", identity.principal().principalId()).orElseThrow();
        assembly.sessionService().adoptWorker(main.scope(), "s_worker_title",
                taskId, main.sessionId(), null, java.time.Instant.now());
        assembly.sessionService().rename("s_worker_title", "本地会话1230");

        assertThat(get("/moss/web/overview?actorSessionId=s_main_label&taskId=" + taskId).body())
                .contains("\"label\":\"本地会话1230\"");
        assertThat(get("/moss/web/session/s_worker_title/dispatch-context"
                + "?actorSessionId=s_main_label&taskId=" + taskId).body())
                .contains("\"label\":\"本地会话1230\"");
        assertThat(get("/moss/web/session/s_worker_title/detail"
                + "?actorSessionId=s_main_label").body())
                .contains("\"label\":\"本地会话1230\"");
    }

    @Test
    void overviewLimitsRoutingStatesAndArchivedDefault() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_overview\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"摘要项目\"}").body(), "taskId");
        for (String worker : new String[] {"s_worker_a", "s_worker_b"}) {
            assertThat(post("/moss/web/task/reserve",
                    "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"" + worker + "\","
                            + "\"parentSessionId\":\"s_main_overview\",\"label\":\"" + worker + "\"}")
                    .statusCode()).isEqualTo(200);
        }
        String base = "/moss/web/overview?actorSessionId=s_main_overview";
        assertThat(count(get(base + "&sessions=1").body(), "\"sessionId\":\"")).isEqualTo(1);
        assertThat(count(get(base + "&sessions=2").body(), "\"sessionId\":\"")).isEqualTo(2);
        assertThat(get(base + "&sessions=0").body()).contains("E_OVERVIEW_LIMIT");
        assertThat(get("/moss/web/session/dispatch-context").statusCode()).isEqualTo(404);
        assertThat(get(base).body()).contains("\"routingState\":\"IDLE\"");

        assembly.sessionService().end("s_worker_a");
        assertThat(get(base).body()).contains("\"routingState\":\"ENDED\"");

        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true,\"actorSessionId\":\"s_main_overview\"}").statusCode())
                .isEqualTo(200);
        assertThat(get(base).body()).doesNotContain(taskId);
        assertThat(get(base + "&archived=only").body()).contains(taskId);
        assertThat(get(base + "&archived=all").body()).contains(taskId);
    }

    @Test
    void reportContextLastTurnAndReportedEvent() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_report\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"回传项目\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_report\","
                        + "\"parentSessionId\":\"s_main_report\",\"label\":\"调研会话\"}")
                .statusCode()).isEqualTo(200);

        // 还没有 TURN_ENDED：两处会话视图与 report-context 的 lastTurn 为 null。
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"lastTurn\":null");
        HttpResponse<String> initial = get("/moss/web/session/s_worker_report/report-context"
                + "?actorSessionId=s_main_report");
        assertThat(initial.statusCode()).isEqualTo(200);
        assertThat(initial.body())
                .contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"taskTitle\":\"回传项目\"")
                .contains("\"label\":\"调研会话\"")
                .contains("\"lastTurn\":null")
                .contains("\"latestResult\":null");
        assertThat(get("/moss/web/session/s_worker_report/report-context"
                + "?actorSessionId=s_worker_report").body())
                .contains("E_NOT_MAIN_SESSION");

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_completed\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"完成结论\"}}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"status\":\"COMPLETED\"")
                .contains("\"reason\":\"completed\"")
                .contains("\"errorCode\":null")
                .contains("\"errorMessage\":null")
                .contains("\"turn\":1");
        assertThat(get("/moss/web/tasks/" + taskId + "?actorSessionId=s_main_report").body())
                .contains("\"lastTurn\":{")
                .contains("\"status\":\"COMPLETED\"");
        HttpResponse<String> completedContext = get(
                "/moss/web/session/s_worker_report/report-context"
                        + "?actorSessionId=s_main_report");
        assertThat(completedContext.body())
                .contains("\"lastAssistantMessage\":\"完成结论\"")
                .contains("\"latestResult\":{")
                .contains("\"summary\":\"完成结论\"");
        var turn1Pack = assembly.resultPackService()
                .findBySession("s_worker_report").orElseThrow();
        long readyAfterTurn1 = assembly.workbenchEventService()
                .listAfter("s_worker_report", 0, 100).stream()
                .filter(event -> event.type() == SessionEventType.RESULT_READY)
                .count();

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_error\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"error\","
                        + "\"error\":{\"code\":\"RATE_LIMIT\",\"message\":\"模型限流\"}}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"status\":\"FAILED\"")
                .contains("\"reason\":\"error\"")
                .contains("\"errorCode\":\"RATE_LIMIT\"")
                .contains("\"errorMessage\":\"模型限流\"");

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_blocked\","
                        + "\"payload\":{\"turn\":3,\"reason\":{\"kind\":\"blocked\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId + "?actorSessionId=s_main_report").body())
                .contains("\"status\":\"FAILED\"")
                .contains("\"reason\":\"blocked\"");

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_max_tokens\","
                        + "\"payload\":{\"turn\":4,\"reason\":{\"kind\":\"max-tokens\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"status\":\"FAILED\"")
                .contains("\"reason\":\"max-tokens\"");

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_stopped\","
                        + "\"payload\":{\"turn\":5,\"reason\":{\"kind\":\"aborted\","
                        + "\"reason\":{\"kind\":\"user\"}}}}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"status\":\"STOPPED\"")
                .contains("\"reason\":\"aborted/user\"");

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_cancelled\","
                        + "\"payload\":{\"turn\":6,\"reason\":{\"kind\":\"aborted\","
                        + "\"reason\":{\"kind\":\"parent\"}}}}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"status\":\"CANCELLED\"")
                .contains("\"reason\":\"aborted/parent\"");

        // 失败轮次不覆盖/不新增 ResultPack，也不新增 RESULT_READY。
        assertThat(assembly.resultPackService().listByTask(taskId)).hasSize(1);
        var packAfterFailures = assembly.resultPackService()
                .findBySession("s_worker_report").orElseThrow();
        assertThat(packAfterFailures.resultId()).isEqualTo(turn1Pack.resultId());
        assertThat(packAfterFailures.summary()).isEqualTo(turn1Pack.summary());
        assertThat(packAfterFailures.createdAt()).isEqualTo(turn1Pack.createdAt());
        assertThat(assembly.workbenchEventService()
                .listAfter("s_worker_report", 0, 100).stream()
                .filter(event -> event.type() == SessionEventType.RESULT_READY)
                .count()).isEqualTo(readyAfterTurn1);
        long resultReadyBefore = assembly.workbenchEventService()
                .listAfter("s_worker_report", 0, 100).stream()
                .filter(event -> event.type() == SessionEventType.RESULT_READY)
                .count();

        // SESSION_REPORTED 落库按 eventId 幂等；不写结果包、不产生待处理。
        String reported = "{\"sessionId\":\"s_worker_report\",\"type\":\"SESSION_REPORTED\","
                + "\"eventId\":\"evt_report_test_1\",\"payload\":{\"status\":\"completed\","
                + "\"delivered\":true,\"workerSessionId\":\"s_worker_report\"}}";
        assertThat(post("/moss/web/events", reported).statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events", reported).statusCode()).isEqualTo(200);
        assertThat(assembly.workbenchEventService().latestOfType(
                "s_worker_report", SessionEventType.SESSION_REPORTED)
                .map(event -> event.payload()).orElse(""))
                .contains("\"delivered\":true");
        assertThat(assembly.workbenchEventService().listAfter("s_worker_report", 0, 100)
                .stream()
                .filter(event -> event.type() == SessionEventType.SESSION_REPORTED)
                .count()).isEqualTo(1L);
        assertThat(assembly.resultPackService().listByTask(taskId)).hasSize(1);
        long resultReadyAfter = assembly.workbenchEventService()
                .listAfter("s_worker_report", 0, 100).stream()
                .filter(event -> event.type() == SessionEventType.RESULT_READY)
                .count();
        assertThat(resultReadyAfter).isEqualTo(resultReadyBefore);

        // lastAssistantMessage 在 report-context 截断到 2000 字。
        String longAssistant = "长".repeat(2500);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_long\","
                        + "\"payload\":{\"turn\":7,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"" + longAssistant + "\"}}")
                .statusCode()).isEqualTo(200);
        String truncatedContext = get("/moss/web/session/s_worker_report/report-context"
                + "?actorSessionId=s_main_report").body();
        assertThat(truncatedContext).contains("\"lastAssistantMessage\":\"" + "长".repeat(2000) + "\"");
        assertThat(truncatedContext).doesNotContain("长".repeat(2001));
        assertThat(truncatedContext).contains("\"latestResult\":{");

        // 下一轮中途 result_submit 覆盖结果包但尚无新 TURN_ENDED：report-context 不得把
        // 新包归到仍是最新的 turn 7，latestResult 应为 null（摘要仍取 turn 7 助手文本）。
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_report\","
                        + "\"actorSessionId\":\"s_worker_report\","
                        + "\"summary\":\"下一轮中途结论\","
                        + "\"openQuestions\":[\"下一轮问题\"]}").statusCode()).isEqualTo(200);
        String afterSubmit = get("/moss/web/session/s_worker_report/report-context"
                + "?actorSessionId=s_main_report").body();
        assertThat(afterSubmit)
                .contains("\"turn\":7")
                .contains("\"latestResult\":null")
                .doesNotContain("下一轮中途结论")
                .doesNotContain("下一轮问题");

        // forked 是合成边界：读模型归入 CANCELLED，不当作失败。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_report\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_report_test_forked\","
                        + "\"payload\":{\"turn\":8,\"reason\":{\"kind\":\"forked\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_report").body())
                .contains("\"status\":\"CANCELLED\"")
                .contains("\"reason\":\"forked\"");

        // 不存在 / 缺 actor / 需要 MAIN 的 actor。
        assertThat(get("/moss/web/session/s_missing_report/report-context"
                + "?actorSessionId=s_main_report").body())
                .contains("E_SESSION_NOT_FOUND");
        assertThat(get("/moss/web/session/s_worker_report/report-context").body())
                .contains("E_ACCESS_DENIED");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true,\"actorSessionId\":\"s_main_report\"}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/session/s_worker_report/report-context"
                + "?actorSessionId=s_main_report").statusCode()).isEqualTo(200);
    }

    private static int count(String text, String needle) {
        int total = 0;
        int index = text.indexOf(needle);
        while (index >= 0) {
            total++;
            index = text.indexOf(needle, index + needle.length());
        }
        return total;
    }

    @Test
    void overviewAndDispatchContextWorkWithoutTurnLedger() throws Exception {
        // Tool Guard / TurnLedger 关闭时，摘要与会话上下文仍可用，running 恒为 false。
        startWorkbench(false);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_noguard\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"无守卫\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_noguard\","
                        + "\"parentSessionId\":\"s_main_noguard\",\"label\":\"worker\"}")
                .statusCode()).isEqualTo(200);
        String longSummary = "长".repeat(250);
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_noguard\","
                        + "\"actorSessionId\":\"s_worker_noguard\","
                        + "\"summary\":\"" + longSummary + "\"}").statusCode())
                .isEqualTo(200);

        assertThat(get("/moss/web/overview?actorSessionId=s_main_noguard").body())
                .contains("\"running\":false")
                .contains("\"routingState\":\"COMPLETED\"")
                .contains("\"summary\":\"" + "长".repeat(199) + "…\"");
        assertThat(get("/moss/web/session/s_worker_noguard/dispatch-context"
                + "?actorSessionId=s_main_noguard").body())
                .contains("\"running\":false");
        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true,\"actorSessionId\":\"s_main_noguard\"}").statusCode())
                .isEqualTo(200);
    }

    @Test
    void sessionRoleReadToolsAndResultSubmitRequireMainOrCaller() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_roles\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"角色校验\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_roles\","
                        + "\"parentSessionId\":\"s_main_roles\",\"label\":\"worker\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_other\","
                        + "\"parentSessionId\":\"s_main_roles\",\"label\":\"other\"}")
                .statusCode()).isEqualTo(200);

        // 角色端点：MAIN / WORKER / 不存在 / 方法。
        HttpResponse<String> mainRole = get("/moss/web/session/s_main_roles/role");
        assertThat(mainRole.statusCode()).isEqualTo(200);
        assertThat(mainRole.body()).contains("\"role\":\"MAIN\"").contains("\"taskId\":null");
        HttpResponse<String> workerRole = get("/moss/web/session/s_worker_roles/role");
        assertThat(workerRole.statusCode()).isEqualTo(200);
        assertThat(workerRole.body())
                .contains("\"role\":\"WORKER\"")
                .contains("\"taskId\":\"" + taskId + "\"");
        assertThat(get("/moss/web/session/s_missing_role/role").statusCode()).isEqualTo(404);
        assertThat(post("/moss/web/session/s_main_roles/role", null).statusCode()).isEqualTo(405);

        // 另一个 Principal 的 MAIN：角色端点 404；带它做 actor 的读/写都被拒绝。
        PrincipalContext other = assembly.server().resolve(
                "t_default", "cli", "other", "Other");
        assembly.server().adoptSession(other, "s_other_main");
        assertThat(get("/moss/web/session/s_other_main/role").statusCode()).isEqualTo(404);
        assertThat(get("/moss/web/tasks?actorSessionId=s_other_main").statusCode())
                .isEqualTo(403);
        assertThat(get("/moss/web/attention?actorSessionId=s_other_main").statusCode())
                .isEqualTo(403);
        HttpResponse<String> crossScopeResult = post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_other_main\","
                        + "\"actorSessionId\":\"s_other_main\",\"summary\":\"越界\"}");
        assertThat(crossScopeResult.statusCode()).isEqualTo(404);
        assertThat(field(crossScopeResult.body(), "error")).isEqualTo("E_RESULT_TARGET");
        // 空 actor 与不传同义（UI/Remote 路径）。
        assertThat(get("/moss/web/tasks?actorSessionId=").statusCode()).isEqualTo(200);

        // 读工具：带 worker actor 403，带 main actor 200，不带 actor 保持 v18 行为。
        assertThat(get("/moss/web/tasks?actorSessionId=s_main_roles").statusCode()).isEqualTo(200);
        HttpResponse<String> workerRead = get("/moss/web/tasks?actorSessionId=s_worker_roles");
        assertThat(workerRead.statusCode()).isEqualTo(403);
        assertThat(field(workerRead.body(), "error")).isEqualTo("E_NOT_MAIN_SESSION");
        assertThat(get("/moss/web/tasks").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId
                + "?actorSessionId=s_main_roles").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId
                + "?actorSessionId=s_worker_roles").statusCode()).isEqualTo(403);
        assertThat(get("/moss/web/tasks/" + taskId).statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention?actorSessionId=s_main_roles").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/attention?actorSessionId=s_worker_roles").statusCode())
                .isEqualTo(403);
        assertThat(get("/moss/web/attention").statusCode()).isEqualTo(200);

        // 结果包只能由同一个 Worker 提交。
        String base = "{\"taskId\":\"" + taskId + "\",\"summary\":\"结果\"";
        HttpResponse<String> missingActor = post("/moss/web/results",
                base + ",\"sessionId\":\"s_worker_roles\"}");
        assertThat(missingActor.statusCode()).isEqualTo(403);
        assertThat(field(missingActor.body(), "error")).isEqualTo("E_NOT_WORKER_SESSION");
        HttpResponse<String> mainActor = post("/moss/web/results",
                base + ",\"sessionId\":\"s_worker_roles\","
                        + "\"actorSessionId\":\"s_main_roles\"}");
        assertThat(mainActor.statusCode()).isEqualTo(403);
        assertThat(field(mainActor.body(), "error")).isEqualTo("E_NOT_WORKER_SESSION");
        // 主会话拿自己的 id 也不能提交结果包。
        HttpResponse<String> mainSelf = post("/moss/web/results",
                base + ",\"sessionId\":\"s_main_roles\","
                        + "\"actorSessionId\":\"s_main_roles\"}");
        assertThat(mainSelf.statusCode()).isEqualTo(403);
        assertThat(field(mainSelf.body(), "error")).isEqualTo("E_NOT_WORKER_SESSION");
        HttpResponse<String> siblingActor = post("/moss/web/results",
                base + ",\"sessionId\":\"s_worker_roles\","
                        + "\"actorSessionId\":\"s_worker_other\"}");
        assertThat(siblingActor.statusCode()).isEqualTo(403);
        assertThat(field(siblingActor.body(), "error")).isEqualTo("E_NOT_WORKER_SESSION");
        assertThat(post("/moss/web/results",
                base + ",\"sessionId\":\"s_worker_roles\","
                        + "\"actorSessionId\":\"s_worker_roles\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body())
                .contains("\"results\":[").contains("结果");
    }

    @Test
    void humanCreatesProjectWorkerWithoutApprovalAndFeedsResultPack() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_human\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"渠道复盘\",\"description\":\"找出掉量原因\"}").body(), "taskId");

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
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("\"archived\":false");

        // 审计：人创建写 WORKER_CREATED，actor=HUMAN；没有 APPROVAL。
        var events = assembly.workbenchEventService()
                .listAfter("s_human_worker", 0, 20);
        assertThat(events).anyMatch(event -> event.type() == SessionEventType.WORKER_CREATED
                && event.payload().contains("\"actor\":\"HUMAN\"")
                && event.payload().contains(taskId)
                && event.payload().contains("\"sessionId\":\"s_human_worker\"")
                && event.payload().contains("\"cwd\":"));
        // 链接 Worker 不再改项目元数据；只剩创建事件。
        assertThat(assembly.workbenchEventService().listAfter("task-" + taskId, 0, 50))
                .noneMatch(event -> event.type() == SessionEventType.TASK_UPDATED);
        assertThat(get("/moss/web/attention").body()).doesNotContain("APPROVAL");

        // 人创建的 Worker 同样写 ResultPack；完成轮次不产生待处理事项。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_human_worker\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"掉量来自素材疲劳\"}}").statusCode())
                .isEqualTo(200);
        assertThat(get("/moss/web/results/s_human_worker").body())
                .contains("掉量来自素材疲劳");
        assertThat(get("/moss/web/attention").body()).doesNotContain("s_human_worker");

        // 重复链接不重复写 WORKER_CREATED。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_human_worker\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.workbenchEventService()
                .listAfter("s_human_worker", 0, 50).stream()
                .filter(event -> event.type() == SessionEventType.WORKER_CREATED)
                .count()).isEqualTo(1);

        // 打开 TURN_ERROR 后，中断才投递；默认关闭时静默。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_human_worker\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"interrupted\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body()).doesNotContain("TURN_ERROR");
        assertThat(put("/moss/web/attention/policies",
                "{\"policies\":[{\"producer\":\"moss.core.events\","
                        + "\"kind\":\"TURN_ERROR\",\"enabled\":true}]}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_human_worker\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":3,\"reason\":{\"kind\":\"interrupted\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention").body())
                .contains("\"kind\":\"TURN_ERROR\"")
                .contains("会话异常结束")
                .contains("turn:s_human_worker:3");

        // 未归档的项目仍可继续挂 Worker。
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_waiting\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_plain_entry\"}").statusCode()).isEqualTo(409);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_plain_entry\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"entry\"}}").statusCode()).isEqualTo(403);
        assertThat(get("/moss/web/results/s_plain_entry").statusCode()).isEqualTo(404);

        // 链接失败清理：只结束未归属 Task 的会话；已归属的拒绝。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_blank_entry\"}").statusCode()).isEqualTo(409);
        assertThat(post("/moss/web/task/session/discard",
                "{\"sessionId\":\"s_blank_entry\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/session/discard",
                "{\"sessionId\":\"s_human_worker\"}").statusCode()).isEqualTo(409);

        // discard 早于 session/created 时留墓碑；迟到的采纳仍然是 pending，不落库。
        assertThat(post("/moss/web/task/session/discard",
                "{\"sessionId\":\"s_late_entry\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_late_entry\"}").statusCode()).isEqualTo(409);
    }

    @Test
    void branchGateReadsSourceProjectAndLinksChild() throws Exception {
        startWorkbench();
        // v17 删除收件箱入口；旧路由不再存在。
        assertThat(get("/moss/web/session/entry").statusCode()).isEqualTo(404);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_branch\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"分支来源\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_source_branch\","
                        + "\"parentSessionId\":\"s_main_branch\",\"label\":\"来源\"}")
                .statusCode()).isEqualTo(200);

        HttpResponse<String> source = get(
                "/moss/web/session/s_source_branch/project");
        assertThat(source.statusCode()).isEqualTo(200);
        assertThat(source.body()).contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"taskTitle\":\"分支来源\"").contains("\"archived\":false");
        assertThat(get("/moss/web/session/s_main_branch/project").body())
                .contains("\"taskId\":null");
        assertThat(get("/moss/web/session/s_missing_branch/project").statusCode())
                .isEqualTo(404);

        HttpResponse<String> linked = post("/moss/web/session/branch",
                "{\"sourceSessionId\":\"s_source_branch\","
                        + "\"childSessionId\":\"s_child_branch\"}");
        assertThat(linked.statusCode()).isEqualTo(200);
        assertThat(linked.body()).contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"role\":\"WORKER\"");
        // 幂等：重复 link 不报错，也不改归属。
        assertThat(post("/moss/web/session/branch",
                "{\"sourceSessionId\":\"s_source_branch\","
                        + "\"childSessionId\":\"s_child_branch\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/tasks/" + taskId).body()).contains("s_child_branch");
        // 插件迟到的 session/created 补报看到已有行：幂等 200，且不能再补一条 ROOT 事件。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_child_branch\"}").statusCode()).isEqualTo(200);
        var adoptedEvents = assembly.workbenchEventService()
                .listAfter("s_child_branch", 0, 50).stream()
                .filter(event -> event.type() == SessionEventType.SESSION_ADOPTED)
                .toList();
        assertThat(adoptedEvents).hasSize(1);
        assertThat(adoptedEvents.getFirst().payload())
                .contains("\"source\":\"BRANCH\"")
                .contains("\"sourceSessionId\":\"s_source_branch\"");

        HttpResponse<String> fromMain = post("/moss/web/session/branch",
                "{\"sourceSessionId\":\"s_main_branch\","
                        + "\"childSessionId\":\"s_child_from_main\"}");
        assertThat(fromMain.statusCode()).isEqualTo(409);
        assertThat(fromMain.body()).contains("E_SESSION_IS_MAIN");
        assertThat(get("/moss/web/session/s_child_from_main/project").statusCode())
                .isEqualTo(404);
    }

    @Test
    void subagentOriginIsIgnoredAndAdoptionIsIdempotent() throws Exception {
        startWorkbench();

        HttpResponse<String> subagent = post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_sub\",\"origin\":\"subagent\"}");
        assertThat(subagent.statusCode()).isEqualTo(200);
        assertThat(subagent.body()).contains("\"accepted\":false").contains("\"reason\":\"subagent\"");
        assertThat(assembly.sessionService().find("s_sub")).isEmpty();

        HttpResponse<String> main = post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_idem\"}");
        assertThat(main.statusCode()).isEqualTo(200);
        assertThat(main.body()).contains("\"role\":\"MAIN\"").contains("\"taskId\":null");
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_idem\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.workbenchEventService().listAfter("s_main_idem", 0, 50).stream()
                .filter(event -> event.type() == SessionEventType.SESSION_ADOPTED)
                .count()).isEqualTo(1);

        HttpResponse<String> parentOnly = post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_parent_only\",\"parentSessionId\":\"s_main_idem\"}");
        assertThat(parentOnly.statusCode()).isEqualTo(409);
        assertThat(parentOnly.body()).contains("E_SESSION_UNASSIGNED");
        assertThat(assembly.sessionService().find("s_parent_only")).isEmpty();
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

        // 归档项目拒绝。
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_human\"}").statusCode()).isEqualTo(200);
        String archivedTask = field(post("/moss/web/tasks",
                "{\"title\":\"已归档\"}").body(), "taskId");
        assertThat(patch("/moss/web/tasks/" + archivedTask,
                "{\"archived\":true}").statusCode()).isEqualTo(200);
        HttpResponse<String> archived = post("/moss/web/task/session",
                "{\"taskId\":\"" + archivedTask + "\",\"sessionId\":\"s_archived\","
                        + "\"cwd\":\"" + cwd + "\"}");
        assertThat(archived.statusCode()).isEqualTo(409);
        assertThat(archived.body()).contains("E_TASK_ARCHIVED");

        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/session",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_archived_second\","
                        + "\"cwd\":\"" + cwd + "\"}").statusCode()).isEqualTo(409);
    }

    @Test
    void linkCannotTouchAnotherPrincipalsSession() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_owner_main\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"owner\"}").body(), "taskId");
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

    @Test
    void preferencesAndProjectInstructionsRoundTrip() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_prefs_main\"}").statusCode()).isEqualTo(200);

        HttpResponse<String> defaults = get("/moss/web/preferences");
        assertThat(defaults.statusCode()).isEqualTo(200);
        assertThat(defaults.body())
                .contains("\"responseStyle\":\"CONCISE\"")
                .contains("\"language\":\"FOLLOW\"")
                .contains("\"formatting\":\"MINIMAL\"")
                .contains("\"instructions\":null");

        HttpResponse<String> saved = put("/moss/web/preferences", """
                {"responseStyle":"STANDARD","language":"ZH","formatting":"STANDARD",
                 "instructions":"先给结论","commonPrompt":"公共覆盖",
                 "mainPrompt":"主会话覆盖","workerPrompt":null,"subagentPrompt":null}
                """);
        assertThat(saved.statusCode()).isEqualTo(200);
        assertThat(saved.body())
                .contains("\"responseStyle\":\"STANDARD\"")
                .contains("\"language\":\"ZH\"")
                .contains("\"instructions\":\"先给结论\"")
                .contains("\"commonPrompt\":\"公共覆盖\"")
                .contains("\"mainPrompt\":\"主会话覆盖\"")
                .contains("\"updatedAt\":\"");
        assertThat(get("/moss/web/preferences").body()).contains("\"responseStyle\":\"STANDARD\"");

        HttpResponse<String> created = post("/moss/web/tasks", """
                {"title":"带提示词的项目","description":"目标与验收",
                 "instructions":"先列来源，再给结论。"}
                """);
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(created.body()).contains("\"instructions\":\"先列来源，再给结论。\"");

        HttpResponse<String> detail = get("/moss/web/tasks/" + taskId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("\"instructions\":\"先列来源，再给结论。\"");

        HttpResponse<String> list = get("/moss/web/tasks?archived=all");
        assertThat(list.body())
                .contains("\"taskId\":\"" + taskId + "\"")
                .doesNotContain("\"instructions\"");

        HttpResponse<String> context = get("/moss/web/prompt-context");
        assertThat(context.statusCode()).isEqualTo(200);
        assertThat(context.body())
                .contains("\"preferences\":{")
                .contains("\"responseStyle\":\"STANDARD\"")
                .contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"instructions\":\"先列来源，再给结论。\"");

        HttpResponse<String> cleared = patch("/moss/web/tasks/" + taskId,
                "{\"instructions\":\"\"}");
        assertThat(cleared.statusCode()).isEqualTo(200);
        assertThat(cleared.body()).contains("\"instructions\":null");

        assertThat(post("/moss/web/prompt-context", null).statusCode()).isEqualTo(405);

        assertThat(put("/moss/web/preferences",
                "{\"responseStyle\":\"NOPE\"}").body())
                .contains("E_PREFERENCE_FIELD");
        assertThat(put("/moss/web/preferences",
                "{\"instructions\":\"" + "x".repeat(8001) + "\"}").body())
                .contains("E_PREFERENCE_TOO_LONG");
        assertThat(post("/moss/web/tasks",
                "{\"title\":\"too long\",\"instructions\":\"" + "x".repeat(8001) + "\"}").body())
                .contains("E_TASK_INSTRUCTIONS");

        // PUT 是完整替换：省略文本字段表示回到内置默认。
        assertThat(put("/moss/web/preferences",
                "{\"responseStyle\":\"CONCISE\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/preferences").body())
                .contains("\"instructions\":null")
                .contains("\"commonPrompt\":null");

        // 跨 Principal：另一个身份看不到前一个的偏好与项目。
        PrincipalContext other = assembly.server().resolve(
                "t_default", "cli", "other", "Other");
        assembly.provisionWorkspace(other);
        control.bind(other);
        assertThat(get("/moss/web/preferences").body())
                .contains("\"responseStyle\":\"CONCISE\"")
                .contains("\"instructions\":null");
        assertThat(get("/moss/web/prompt-context").body())
                .contains("\"tasks\":[]");
    }

    @Test
    void preferencesReportUnavailableWithoutService() throws Exception {
        assembly = assembly("record");
        assembly.server().start();
        control = new MossWebControl(assembly.server(), "t_default", "cli", "owner", "Owner",
                TOKEN, null, assembly.turnLedger(), assembly.webTurns(), assembly.taskService(),
                assembly.attentionService(), assembly.resultPackService(),
                assembly.workbenchEventService(), assembly.sessionService(),
                assembly.attentionPolicyService(), null);
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        assembly.provisionWorkspace(identity);
        control.bind(identity);
        control.start();

        assertThat(get("/moss/web/preferences").statusCode()).isEqualTo(503);
        assertThat(get("/moss/web/prompt-context").statusCode()).isEqualTo(503);
    }

    @Test
    void disposeMarksDormantKeepsHistoryAndReAdoptionRevives() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_dormant\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"休眠项目\"}").body(),
                "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_dormant\","
                        + "\"parentSessionId\":\"s_main_dormant\",\"label\":\"休眠会话\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_dormant\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"休眠前的结论\"}}").statusCode())
                .isEqualTo(200);
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_dormant\","
                        + "\"actorSessionId\":\"s_worker_dormant\",\"summary\":\"休眠前的结果\"}")
                .statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/session/disposed",
                "{\"sessionId\":\"s_worker_dormant\"}").statusCode()).isEqualTo(200);
        Session dormant = assembly.sessionService().find("s_worker_dormant").orElseThrow();
        assertThat(dormant.status()).isEqualTo(SessionStatus.DORMANT);
        assertThat(dormant.resumable()).isTrue();
        assertThat(assembly.workbenchEventService().latestOfType(
                "s_worker_dormant", SessionEventType.SESSION_DISPOSED)
                .map(event -> event.payload()).orElse(""))
                .contains("\"reason\":\"host-disposed\"");
        assertThat(assembly.workbenchEventService().listAfter("s_worker_dormant", 0, 50))
                .noneMatch(event -> event.type() == SessionEventType.SESSION_ENDED);

        HttpResponse<String> context = get(
                "/moss/web/session/s_worker_dormant/dispatch-context"
                        + "?actorSessionId=s_main_dormant&taskId=" + taskId);
        assertThat(context.statusCode()).isEqualTo(200);
        assertThat(context.body())
                .contains("\"status\":\"DORMANT\"")
                .contains("\"resumable\":true")
                .contains("\"dormant\":true")
                .contains("\"lifecycle\":\"DORMANT\"");

        HttpResponse<String> detail = get(
                "/moss/web/session/s_worker_dormant/detail?actorSessionId=s_main_dormant");
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body())
                .contains("\"status\":\"DORMANT\"")
                .contains("\"state\":\"DORMANT\"")
                .contains("\"resumable\":true")
                .contains("\"dormant\":true")
                .contains("\"summary\":\"休眠前的结果\"")
                .contains("\"lastAssistantMessage\":\"休眠前的结论\"");

        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_worker_dormant\"}").statusCode()).isEqualTo(200);
        Session revived = assembly.sessionService().find("s_worker_dormant").orElseThrow();
        assertThat(revived.status()).isEqualTo(SessionStatus.ACTIVE);
        assertThat(revived.role()).isEqualTo(SessionRole.WORKER);
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_dormant\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.sessionService().find("s_main_dormant").orElseThrow().status())
                .isEqualTo(SessionStatus.ACTIVE);
    }

    @Test
    void sessionDetailReturnsReadModelAndRestrictsActors() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_detail\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"详情项目\"}").body(),
                "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_detail\","
                        + "\"parentSessionId\":\"s_main_detail\",\"label\":\"详情会话\"}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> openAttention = post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"TOOL_APPROVAL\",\"title\":\"等确认\","
                        + "\"refs\":{\"taskId\":\"" + taskId + "\","
                        + "\"sessionId\":\"s_worker_detail\"},"
                        + "\"dedupeKey\":\"detail-open\"}");
        assertThat(openAttention.statusCode()).isEqualTo(201);
        String openId = field(openAttention.body(), "attentionId");
        HttpResponse<String> closedAttention = post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"TOOL_APPROVAL\",\"title\":\"已确认\","
                        + "\"refs\":{\"taskId\":\"" + taskId + "\","
                        + "\"sessionId\":\"s_worker_detail\"},"
                        + "\"dedupeKey\":\"detail-closed\"}");
        String closedId = field(closedAttention.body(), "attentionId");
        assertThat(post("/moss/web/attention/" + closedId + "/transition",
                "{\"to\":\"RESOLVED\",\"by\":\"user\"}").statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_detail\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"" + "x".repeat(2500) + "\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_detail\","
                        + "\"actorSessionId\":\"s_worker_detail\",\"summary\":\"详情摘要\","
                        + "\"openQuestions\":[\"问题1\",\"问题2\",\"问题3\",\"问题4\"],"
                        + "\"nextSteps\":[\"下一步1\",\"下一步2\",\"下一步3\"]}")
                .statusCode()).isEqualTo(200);

        HttpResponse<String> detail = get(
                "/moss/web/session/s_worker_detail/detail?actorSessionId=s_main_detail");
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body())
                .contains("\"taskId\":\"" + taskId + "\"")
                .contains("\"taskTitle\":\"详情项目\"")
                .contains("\"archived\":false")
                .contains("\"sessionId\":\"s_worker_detail\"")
                .contains("\"label\":\"详情会话\"")
                .contains("\"role\":\"WORKER\"")
                .contains("\"state\":\"NEEDS\"")
                .contains("\"resumable\":true")
                .contains("\"dormant\":false")
                .contains("\"running\":false")
                .contains("\"status\":\"COMPLETED\"")
                .contains("\"latestResult\":{")
                .contains("详情摘要")
                .contains("问题4")
                .contains("下一步3")
                .contains("\"lastAssistantMessage\":\"" + "x".repeat(2000) + "\"")
                .doesNotContain("x".repeat(2001))
                .contains("\"attention\":[")
                .contains(openId)
                .doesNotContain(closedId);

        HttpResponse<String> mainDetail = get(
                "/moss/web/session/s_main_detail/detail?actorSessionId=s_main_detail");
        assertThat(mainDetail.statusCode()).isEqualTo(200);
        assertThat(mainDetail.body())
                .contains("\"taskId\":null")
                .contains("\"role\":\"MAIN\"")
                .contains("\"latestResult\":null");

        assertThat(get("/moss/web/session/s_worker_detail/detail").statusCode())
                .isEqualTo(400);
        assertThat(get("/moss/web/session/s_worker_detail/detail"
                + "?actorSessionId=s_worker_detail").statusCode()).isEqualTo(403);
        assertThat(get("/moss/web/attention/" + openId
                + "?actorSessionId=s_main_detail").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/attention/" + openId
                + "?actorSessionId=s_worker_detail").statusCode()).isEqualTo(403);
    }

    @Test
    void overviewFiltersByStateAndCountsAllSessions() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_states\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"状态项目\"}").body(),
                "taskId");
        for (String worker : List.of("s_needs", "s_running", "s_waiting", "s_done",
                "s_idle", "s_dormant", "s_ended")) {
            assertThat(post("/moss/web/task/reserve",
                    "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"" + worker + "\","
                            + "\"parentSessionId\":\"s_main_states\","
                            + "\"label\":\"" + worker + "\"}").statusCode())
                    .isEqualTo(200);
        }
        assertThat(post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"TOOL_APPROVAL\",\"title\":\"待处理\","
                        + "\"refs\":{\"taskId\":\"" + taskId + "\","
                        + "\"sessionId\":\"s_needs\"},"
                        + "\"dedupeKey\":\"states-needs\"}").statusCode()).isEqualTo(201);
        assertThat(post("/moss/web/turn/authorize",
                "{\"sessionId\":\"s_running\",\"turn\":1}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_waiting\","
                        + "\"actorSessionId\":\"s_waiting\",\"summary\":\"待输入\","
                        + "\"openQuestions\":[\"还差什么\"]}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_done\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"完成\"}}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/disposed",
                "{\"sessionId\":\"s_dormant\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/session/s_ended/unresumable",
                "{\"actorSessionId\":\"s_main_states\",\"taskId\":\"" + taskId + "\","
                        + "\"reason\":\"history-unavailable\"}").statusCode()).isEqualTo(200);

        HttpResponse<String> limited = get("/moss/web/overview?actorSessionId=s_main_states"
                + "&sessions=1");
        assertThat(limited.statusCode()).isEqualTo(200);
        assertThat(limited.body()).contains(
                "\"counts\":{\"RUNNING\":1,\"NEEDS\":1,\"WAITING_INPUT\":1,"
                        + "\"COMPLETED_UNREAD\":1,\"IDLE\":1,\"DORMANT\":1,\"ENDED\":1}");

        for (String state : List.of("RUNNING", "NEEDS", "WAITING_INPUT",
                "COMPLETED_UNREAD", "IDLE", "DORMANT", "ENDED")) {
            HttpResponse<String> filtered = get("/moss/web/overview?actorSessionId=s_main_states"
                    + "&state=" + state + "&sessions=10");
            assertThat(filtered.statusCode()).isEqualTo(200);
            String expected = switch (state) {
                case "RUNNING" -> "s_running";
                case "NEEDS" -> "s_needs";
                case "WAITING_INPUT" -> "s_waiting";
                case "COMPLETED_UNREAD" -> "s_done";
                case "IDLE" -> "s_idle";
                case "DORMANT" -> "s_dormant";
                case "ENDED" -> "s_ended";
                default -> "";
            };
            assertThat(filtered.body()).contains("\"sessionId\":\"" + expected + "\"");
            assertThat(filtered.body()).contains(
                    "\"counts\":{\"RUNNING\":1,\"NEEDS\":1,\"WAITING_INPUT\":1,"
                            + "\"COMPLETED_UNREAD\":1,\"IDLE\":1,\"DORMANT\":1,\"ENDED\":1}");
            for (String other : List.of("s_needs", "s_running", "s_waiting", "s_done",
                    "s_idle", "s_dormant", "s_ended")) {
                if (!other.equals(expected)) {
                    assertThat(filtered.body()).doesNotContain("\"sessionId\":\"" + other + "\"");
                }
            }
        }
        assertThat(get("/moss/web/overview?actorSessionId=s_main_states&state=BROKEN")
                .statusCode()).isEqualTo(400);
        assertThat(get("/moss/web/overview?actorSessionId=s_main_states&state=BROKEN")
                .body()).contains("E_OVERVIEW_STATE");
        HttpResponse<String> taskFilter = get("/moss/web/overview?actorSessionId=s_main_states"
                + "&taskId=" + taskId);
        assertThat(taskFilter.body()).contains("\"taskId\":\"" + taskId + "\"");
        HttpResponse<String> missingTask = get("/moss/web/overview?actorSessionId=s_main_states"
                + "&taskId=t_missing");
        assertThat(missingTask.body()).contains("\"tasks\":[]")
                .contains("\"ENDED\":0");
    }

    @Test
    void mainSessionCanBeMarkedUnresumableThenNewRootBecomesMain() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_lost\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> ended = post("/moss/web/session/s_main_lost/unresumable",
                "{\"actorSessionId\":\"s_main_lost\",\"reason\":\"history-unavailable\"}");
        assertThat(ended.statusCode()).isEqualTo(200);
        assertThat(ended.body()).contains("\"status\":\"ENDED\"").contains("\"resumable\":false");
        assertThat(assembly.workbenchEventService().listAfter("s_main_lost", 0, 50))
                .anySatisfy(event -> {
                    assertThat(event.type()).isEqualTo(SessionEventType.SESSION_ENDED);
                    assertThat(event.payload())
                            .contains("\"reason\":\"history-unavailable\"");
                });
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_replacement\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/session/main").body())
                .contains("\"sessionId\":\"s_main_replacement\"");
    }

    @Test
    void unresumableEndsWorkerAndKeepsHistory() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_end\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"终态项目\"}").body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_end\","
                        + "\"parentSessionId\":\"s_main_end\",\"label\":\"终态会话\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_end\",\"type\":\"TURN_ENDED\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"最后一条结论\"}}").statusCode())
                .isEqualTo(200);
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_end\","
                        + "\"actorSessionId\":\"s_worker_end\",\"summary\":\"已保存结果\"}")
                .statusCode()).isEqualTo(200);

        HttpResponse<String> ended = post("/moss/web/session/s_worker_end/unresumable",
                "{\"actorSessionId\":\"s_main_end\",\"taskId\":\"" + taskId + "\","
                        + "\"reason\":\"history-unavailable\"}");
        assertThat(ended.statusCode()).isEqualTo(200);
        assertThat(ended.body())
                .contains("\"status\":\"ENDED\"")
                .contains("\"resumable\":false")
                .contains("\"dormant\":false");
        assertThat(assembly.sessionService().find("s_worker_end").orElseThrow().status())
                .isEqualTo(SessionStatus.ENDED);
        assertThat(assembly.workbenchEventService().latestOfType(
                "s_worker_end", SessionEventType.SESSION_ENDED)
                .map(event -> event.payload()).orElse(""))
                .contains("\"source\":\"MAIN\"")
                .contains("\"reason\":\"history-unavailable\"");
        // 重复调用幂等：不再追加 SESSION_ENDED。
        assertThat(post("/moss/web/session/s_worker_end/unresumable",
                "{\"actorSessionId\":\"s_main_end\",\"taskId\":\"" + taskId + "\"}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.workbenchEventService().listAfter("s_worker_end", 0, 50)
                .stream()
                .filter(event -> event.type() == SessionEventType.SESSION_ENDED)
                .count()).isEqualTo(1);

        // 真正结束后历史/结果仍可读，且拒绝非 MAIN / 错项目。
        assertThat(get("/moss/web/session/s_worker_end/detail?actorSessionId=s_main_end").body())
                .contains("\"status\":\"ENDED\"")
                .contains("\"resumable\":false")
                .contains("已保存结果")
                .contains("最后一条结论");
        assertThat(post("/moss/web/session/s_worker_end/unresumable",
                "{\"actorSessionId\":\"s_worker_end\"}").statusCode()).isEqualTo(403);
        assertThat(post("/moss/web/session/s_worker_end/unresumable",
                "{\"actorSessionId\":\"s_main_end\",\"taskId\":\"t_other\"}").statusCode())
                .isEqualTo(409);
    }

    @Test
    void stopReportsClearedQueueAndRecordsAudit() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_stopq\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"清队列项目\"}").body(),
                "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_stopq\","
                        + "\"parentSessionId\":\"s_main_stopq\",\"label\":\"清队列会话\"}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> stopped = post("/moss/web/session/s_worker_stopq/stop",
                "{\"actorSessionId\":\"s_main_stopq\",\"taskId\":\"" + taskId + "\","
                        + "\"stopped\":true,\"clearQueue\":true,\"clearedQueue\":2}");
        assertThat(stopped.statusCode()).isEqualTo(200);
        assertThat(stopped.body()).contains("\"stopped\":true")
                .contains("\"clearedQueue\":2");
        assertThat(assembly.workbenchEventService().latestOfType(
                "s_worker_stopq", SessionEventType.SESSION_CONTINUE_REJECTED)
                .map(event -> event.payload()).orElse(""))
                .contains("\"clearQueue\":true")
                .contains("\"clearedQueue\":2");
        // clearQueue 不结束会话，仍可接续。
        assertThat(assembly.sessionService().find("s_worker_stopq").orElseThrow().resumable())
                .isTrue();
    }

    @Test
    void dispatchedTaskCreationCarriesPlanAuditAndSpawnFailureEndsWithEvent() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_audit\"}").statusCode()).isEqualTo(200);
        HttpResponse<String> created = post("/moss/web/tasks",
                "{\"title\":\"批次项目\",\"planId\":\"dp_audit\","
                        + "\"batchId\":\"db_audit\",\"index\":2}");
        assertThat(created.statusCode()).isEqualTo(201);
        String taskId = field(created.body(), "taskId");
        assertThat(assembly.workbenchEventService().listAfter("task-" + taskId, 0, 50))
                .anySatisfy(event -> {
                    assertThat(event.type()).isEqualTo(SessionEventType.TASK_CREATED);
                    assertThat(event.payload())
                            .contains("\"planId\":\"dp_audit\"")
                            .contains("\"batchId\":\"db_audit\"")
                            .contains("\"index\":2");
                });

        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_fail\","
                        + "\"parentSessionId\":\"s_main_audit\",\"label\":\"失败会话\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/task/spawn-failed",
                "{\"sessionId\":\"s_worker_fail\"}").statusCode()).isEqualTo(200);
        assertThat(assembly.sessionService().find("s_worker_fail").orElseThrow().resumable())
                .isFalse();
        assertThat(assembly.workbenchEventService().listAfter("s_worker_fail", 0, 50))
                .anySatisfy(event -> {
                    assertThat(event.type()).isEqualTo(SessionEventType.SESSION_ENDED);
                    assertThat(event.payload()).contains("\"reason\":\"create-failed\"");
                });
    }

    @Test
    void dispatchEventsPersistAndAreIdempotent() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_dispatch_evt\"}").statusCode()).isEqualTo(200);
        String proposed = "{\"sessionId\":\"s_main_dispatch_evt\","
                + "\"type\":\"DISPATCH_PROPOSED\",\"eventId\":\"evt_dispatch_prop_dp_test\","
                + "\"payload\":{\"planId\":\"dp_test\",\"targets\":[]}}";
        assertThat(post("/moss/web/events", proposed).statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events", proposed).statusCode()).isEqualTo(200);
        String executed = "{\"sessionId\":\"s_main_dispatch_evt\","
                + "\"type\":\"DISPATCH_EXECUTED\",\"eventId\":\"evt_dispatch_exec_dp_test\","
                + "\"payload\":{\"planId\":\"dp_test\",\"results\":[]}}";
        assertThat(post("/moss/web/events", executed).statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events", executed).statusCode()).isEqualTo(200);
        var events = assembly.workbenchEventService()
                .listAfter("s_main_dispatch_evt", 0, 50);
        assertThat(events.stream()
                .filter(event -> event.type() == SessionEventType.DISPATCH_PROPOSED)
                .count()).isEqualTo(1);
        assertThat(events.stream()
                .filter(event -> event.type() == SessionEventType.DISPATCH_EXECUTED)
                .count()).isEqualTo(1);
        assertThat(events).anyMatch(event -> event.payload().contains("\"planId\":\"dp_test\""));
    }

    @Test
    void turnCompletionCreatesNotificationsAndSkipsChildReportsFailuresAndArchived() throws Exception {
        startWorkbench();
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        var pairing = assembly.notificationService().startPairing(identity.principal());
        String deviceId = assembly.notificationService()
                .pairDevice(pairing.code(), "测试手机").deviceId();

        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_notify\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"本地服务验证\"}").body(),
                "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_notify\","
                        + "\"parentSessionId\":\"s_main_notify\",\"label\":\"本地验证会话\"}")
                .statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_notify\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_notify_worker_1\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"结论：LOCAL_V34_OK。\"}}")
                .statusCode()).isEqualTo(200);
        var pending = assembly.notificationService().pendingForDevice(deviceId);
        assertThat(pending).hasSize(1);
        assertThat(pending.getFirst().title())
                .isEqualTo("《本地服务验证》/《本地验证会话》已完成");
        assertThat(pending.getFirst().body()).isEqualTo("结论：LOCAL_V34_OK。");

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_notify\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_notify_worker_aborted\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"aborted\"}}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).hasSize(1);

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_main_notify\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_notify_child_report\","
                        + "\"payload\":{\"turn\":1,\"trigger\":\"CHILD_REPORT\","
                        + "\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"自动回执\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).hasSize(1);

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_main_notify\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_notify_main_1\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"  第一行\\n\\n 第二行  \"}}")
                .statusCode()).isEqualTo(200);
        var withMain = assembly.notificationService().pendingForDevice(deviceId);
        assertThat(withMain).hasSize(2);
        assertThat(withMain.get(1).title()).isEqualTo("主会话已完成");
        assertThat(withMain.get(1).body()).isEqualTo("第一行 第二行");

        assertThat(patch("/moss/web/tasks/" + taskId,
                "{\"archived\":true,\"actorSessionId\":\"s_main_notify\"}").statusCode())
                .isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_notify\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_notify_worker_archived\","
                        + "\"payload\":{\"turn\":3,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"归档后完成\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).hasSize(2);
    }

    @Test
    void turnCompletionSkipsWaitingInputAndOpenAttention() throws Exception {
        startWorkbench();
        PrincipalContext identity = assembly.server().resolve(
                "t_default", "cli", "owner", "Owner");
        var pairing = assembly.notificationService().startPairing(identity.principal());
        String deviceId = assembly.notificationService()
                .pairDevice(pairing.code(), "测试手机").deviceId();

        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_wait\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"等待输入验证\"}")
                .body(), "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_wait\","
                        + "\"parentSessionId\":\"s_main_wait\",\"label\":\"待输入会话\"}")
                .statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_wait\","
                        + "\"actorSessionId\":\"s_worker_wait\","
                        + "\"summary\":\"等待补充官方价格\","
                        + "\"openQuestions\":[\"官方价格页待补\"]}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_wait\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_wait_input\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"还差官方价格页\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).isEmpty();

        String attentionId = field(post("/moss/web/attention",
                "{\"producer\":\"moss.approval\",\"kind\":\"APPROVAL\","
                        + "\"title\":\"等审批\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_main_wait\"},"
                        + "\"dedupeKey\":\"approval:notify:" + taskId + "\"}")
                .body(), "attentionId");
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_main_wait\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_wait_attention\","
                        + "\"payload\":{\"turn\":1,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"等待审批\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).isEmpty();

        assertThat(post("/moss/web/attention/" + attentionId + "/transition",
                "{\"to\":\"RESOLVED\",\"by\":\"user\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_main_wait\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_wait_attention_resolved\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"审批后完成\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).hasSize(1);

        // 下一轮没有新的待决问题（result_submit 省略 openQuestions）应恢复完成通知，
        // 不被上一轮遗留的 ResultPack.openQuestions 永久抑制。
        assertThat(post("/moss/web/results",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_wait\","
                        + "\"actorSessionId\":\"s_worker_wait\","
                        + "\"summary\":\"已按答复补充\"}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_wait\",\"type\":\"TURN_ENDED\","
                        + "\"eventId\":\"evt_wait_worker_resolved\","
                        + "\"payload\":{\"turn\":2,\"reason\":{\"kind\":\"completed\"},"
                        + "\"lastAssistantMessage\":\"已按答复补充\"}}")
                .statusCode()).isEqualTo(200);
        assertThat(assembly.notificationService().pendingForDevice(deviceId)).hasSize(2);
    }

    @Test
    void assignmentControlApiIsIdempotentAndStageDerived() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_asg_api\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"Assignment API\"}").body(),
                "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_asg_api\","
                        + "\"parentSessionId\":\"s_main_asg_api\",\"label\":\"worker\"}")
                .statusCode()).isEqualTo(200);
        HttpResponse<String> created = post("/moss/web/assignments",
                "{\"requestId\":\"req_api_1\",\"actorSessionId\":\"s_main_asg_api\","
                        + "\"targetSessionId\":\"s_worker_asg_api\",\"mode\":\"continue\","
                        + "\"title\":\"调研\",\"briefMessageId\":\"msg_api_1\"}");
        assertThat(created.statusCode()).isEqualTo(200);
        assertThat(created.body()).contains("\"created\":true");
        String assignmentId = field(created.body(), "assignmentId");
        assertThat(assignmentId).isNotBlank();
        assertThat(created.body()).contains("\"stage\":\"QUEUED\"");
        HttpResponse<String> duplicate = post("/moss/web/assignments",
                "{\"requestId\":\"req_api_1\",\"actorSessionId\":\"s_main_asg_api\","
                        + "\"targetSessionId\":\"s_worker_asg_api\",\"mode\":\"continue\","
                        + "\"title\":\"调研\",\"briefMessageId\":\"msg_api_1\"}");
        assertThat(duplicate.statusCode()).isEqualTo(200);
        assertThat(duplicate.body()).contains("\"created\":false")
                .contains("\"assignmentId\":\"" + assignmentId + "\"");
        assertThat(post("/moss/web/assignments",
                "{\"requestId\":\"req_api_1\",\"actorSessionId\":\"s_main_asg_api\","
                        + "\"targetSessionId\":\"s_worker_asg_api\",\"mode\":\"continue\","
                        + "\"title\":\"不同标题\",\"briefMessageId\":\"msg_api_1\"}")
                .statusCode()).isEqualTo(409);
        assertThat(post("/moss/web/assignments",
                "{\"requestId\":\"req_api_2\",\"actorSessionId\":\"s_main_asg_api\","
                        + "\"targetSessionId\":\"s_main_asg_api\",\"mode\":\"continue\"}")
                .statusCode()).isEqualTo(400);

        assertThat(post("/moss/web/assignments/" + assignmentId + "/delivery",
                "{\"action\":\"dispatched\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/assignments/" + assignmentId).body())
                .contains("\"stage\":\"DISPATCHING\"");
        assertThat(post("/moss/web/assignments/" + assignmentId + "/delivery",
                "{\"action\":\"acked\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/assignments/" + assignmentId).body())
                .contains("\"stage\":\"RUNNING\"");
        assertThat(post("/moss/web/assignments/" + assignmentId + "/reports",
                "{\"messageId\":\"msg_api_report\",\"kind\":\"ready\","
                        + "\"summary\":\"完成\",\"sourceSessionId\":\"s_worker_asg_api\","
                        + "\"artifacts\":[\"files/a.md\",\"files/b.md\"],"
                        + "\"sourceTurnId\":\"1\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/assignments/" + assignmentId + "/reports",
                "{\"messageId\":\"msg_api_bad\",\"kind\":\"progress\","
                        + "\"summary\":\"坏产物\",\"artifactRefs\":\"[not-json]\","
                        + "\"sourceSessionId\":\"s_worker_asg_api\"}")
                .statusCode()).isEqualTo(400);
        HttpResponse<String> detail = get("/moss/web/assignments/" + assignmentId);
        assertThat(detail.statusCode()).isEqualTo(200);
        assertThat(detail.body()).contains("\"stage\":\"REPORTED\"")
                .contains("\"kind\":\"ready\"")
                .contains("\"artifactRefs\":[\"files/a.md\",\"files/b.md\"]")
                .contains("\"messageId\":\"msg_api_report\"");
        HttpResponse<String> sessionDetail = get(
                "/moss/web/session/s_worker_asg_api/detail?actorSessionId=s_main_asg_api");
        assertThat(sessionDetail.statusCode()).isEqualTo(200);
        assertThat(sessionDetail.body())
                .contains("\"latestAssignment\"")
                .contains("\"assignmentId\":\"" + assignmentId + "\"")
                .contains("\"stage\":\"REPORTED\"")
                .contains("\"latestReport\"");
        assertThat(get("/moss/web/overview?actorSessionId=s_main_asg_api").body())
                .contains("\"latestAssignment\"")
                .contains("\"assignmentId\":\"" + assignmentId + "\"");
        // 已有终态 Report 不被取消覆盖。
        assertThat(post("/moss/web/assignments/" + assignmentId + "/cancel",
                "{\"reason\":\"stopped\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/assignments/" + assignmentId).body())
                .contains("\"stage\":\"REPORTED\"");
        assertThat(get("/moss/web/assignments?requestId=req_api_1").body())
                .contains("\"assignmentId\":\"" + assignmentId + "\"");
    }

    @Test
    void assignmentAttachesEventsAttentionAndStopCancellation() throws Exception {
        startWorkbench();
        assertThat(post("/moss/web/session/adopted",
                "{\"sessionId\":\"s_main_asg_attr\"}").statusCode()).isEqualTo(200);
        String taskId = field(post("/moss/web/tasks",
                "{\"title\":\"Assignment 归因\"}").body(),
                "taskId");
        assertThat(post("/moss/web/task/reserve",
                "{\"taskId\":\"" + taskId + "\",\"sessionId\":\"s_worker_asg_attr\","
                        + "\"parentSessionId\":\"s_main_asg_attr\",\"label\":\"worker\"}")
                .statusCode()).isEqualTo(200);
        String assignmentId = field(post("/moss/web/assignments",
                "{\"requestId\":\"req_attr_1\",\"actorSessionId\":\"s_main_asg_attr\","
                        + "\"targetSessionId\":\"s_worker_asg_attr\",\"mode\":\"continue\","
                        + "\"title\":\"调研\",\"briefMessageId\":\"msg_attr_1\"}").body(),
                "assignmentId");
        assertThat(post("/moss/web/assignments/" + assignmentId + "/delivery",
                "{\"action\":\"dispatched\"}").statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/assignments/" + assignmentId + "/delivery",
                "{\"action\":\"acked\"}").statusCode()).isEqualTo(200);

        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_asg_attr\",\"type\":\"TURN_STARTED\","
                        + "\"eventId\":\"evt_attr_assignment\",\"assignmentId\":\""
                        + assignmentId + "\",\"messageId\":\"msg_attr_1\","
                        + "\"source\":\"MAIN_ASSIGNMENT\","
                        + "\"payload\":{\"turn\":1}}")
                .statusCode()).isEqualTo(200);
        List<io.github.grandtheory.moss.domain.SessionEvent> stored =
                assembly.workbenchEventService().listAfter("s_worker_asg_attr", 0, 50);
        assertThat(stored).anySatisfy(event -> {
            assertThat(event.eventId()).isEqualTo("evt_attr_assignment");
            assertThat(event.assignmentId()).isEqualTo(assignmentId);
            assertThat(event.messageId()).isEqualTo("msg_attr_1");
            assertThat(event.source())
                    .isEqualTo(io.github.grandtheory.moss.domain.SessionEventSource.MAIN_ASSIGNMENT);
        });

        // 主会话触发的轮次里产生 Attention：关联到当前轮 Assignment。
        HttpResponse<String> attention = post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"ASK_QUESTION\","
                        + "\"title\":\"等待选择\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_worker_asg_attr\"}}");
        assertThat(attention.statusCode()).isEqualTo(201);
        assertThat(attention.body()).contains("\"assignmentId\":\"" + assignmentId + "\"");
        String attentionId = field(attention.body(), "attentionId");
        assertThat(get("/moss/web/assignments/" + assignmentId).body())
                .contains("\"stage\":\"WAITING_INPUT\"");
        assertThat(post("/moss/web/attention/" + attentionId + "/transition",
                "{\"to\":\"RESOLVED\",\"by\":\"user\"}").statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/assignments/" + assignmentId).body())
                .contains("\"stage\":\"RUNNING\"");

        // 人类直接轮次即使同 Session 还有历史 active Assignment，也不能伪造关联。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_asg_attr\",\"type\":\"TURN_STARTED\","
                        + "\"eventId\":\"evt_attr_human\",\"source\":\"HUMAN\","
                        + "\"payload\":{\"turn\":2}}")
                .statusCode()).isEqualTo(200);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_asg_attr\",\"type\":\"TURN_STARTED\","
                        + "\"eventId\":\"evt_attr_bad_source\",\"source\":\"NOPE\","
                        + "\"payload\":{\"turn\":3}}")
                .statusCode()).isEqualTo(400);
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_asg_attr\",\"type\":\"TURN_STARTED\","
                        + "\"eventId\":\"evt_attr_unknown_assignment\","
                        + "\"assignmentId\":\"asg_missing\",\"source\":\"MAIN_ASSIGNMENT\","
                        + "\"payload\":{\"turn\":4}}")
                .statusCode()).isEqualTo(400);
        stored = assembly.workbenchEventService().listAfter("s_worker_asg_attr", 0, 50);
        assertThat(stored).anySatisfy(event -> {
            assertThat(event.eventId()).isEqualTo("evt_attr_human");
            assertThat(event.source())
                    .isEqualTo(io.github.grandtheory.moss.domain.SessionEventSource.HUMAN);
            assertThat(event.assignmentId()).isNull();
        });
        HttpResponse<String> humanAttention = post("/moss/web/attention",
                "{\"producer\":\"moss.tools\",\"kind\":\"ASK_QUESTION\","
                        + "\"title\":\"人类轮次提问\",\"refs\":{\"taskId\":\"" + taskId
                        + "\",\"sessionId\":\"s_worker_asg_attr\"}}");
        assertThat(humanAttention.statusCode()).isEqualTo(201);
        assertThat(humanAttention.body()).contains("\"assignmentId\":null");
        assertThat(get("/moss/web/assignments/" + assignmentId).body())
                .contains("\"stage\":\"RUNNING\"");
        assertThat(post("/moss/web/attention/"
                + field(humanAttention.body(), "attentionId") + "/transition",
                "{\"to\":\"RESOLVED\",\"by\":\"user\"}").statusCode()).isEqualTo(200);

        // 当前轮重新由 Assignment 触发；排队中的 B 不应被“只停当前轮”误取消。
        assertThat(post("/moss/web/events",
                "{\"sessionId\":\"s_worker_asg_attr\",\"type\":\"TURN_STARTED\","
                        + "\"eventId\":\"evt_attr_assignment_running\",\"assignmentId\":\""
                        + assignmentId + "\",\"messageId\":\"msg_attr_1\","
                        + "\"source\":\"MAIN_ASSIGNMENT\",\"payload\":{\"turn\":3}}")
                .statusCode()).isEqualTo(200);
        String queuedId = field(post("/moss/web/assignments",
                "{\"requestId\":\"req_attr_2\",\"actorSessionId\":\"s_main_asg_attr\","
                        + "\"targetSessionId\":\"s_worker_asg_attr\",\"mode\":\"continue\","
                        + "\"title\":\"排队任务\",\"briefMessageId\":\"msg_attr_2\"}").body(),
                "assignmentId");
        assertThat(post("/moss/web/assignments/" + queuedId + "/delivery",
                "{\"action\":\"dispatched\"}").statusCode()).isEqualTo(200);

        // session_stop 停当前轮写 stopped；清队列按 clearedRequestIds 写 queue-cleared；不伪造 Report。
        assertThat(post("/moss/web/session/s_worker_asg_attr/stop",
                "{\"actorSessionId\":\"s_main_asg_attr\",\"taskId\":\"" + taskId + "\","
                        + "\"stopped\":true}").statusCode()).isEqualTo(200);
        HttpResponse<String> stoppedDetail = get("/moss/web/assignments/" + assignmentId);
        assertThat(stoppedDetail.body())
                .contains("\"stage\":\"CANCELLED\"")
                .contains("\"cancelReason\":\"stopped\"");
        assertThat(get("/moss/web/assignments/" + queuedId).body())
                .doesNotContain("\"stage\":\"CANCELLED\"")
                .contains("\"stage\":\"DISPATCHING\"");
        assertThat(post("/moss/web/session/s_worker_asg_attr/stop",
                "{\"actorSessionId\":\"s_main_asg_attr\",\"taskId\":\"" + taskId + "\","
                        + "\"stopped\":false,\"clearQueue\":true,\"clearedQueue\":1,"
                        + "\"clearedRequestIds\":[\"req_attr_2\"]}")
                .statusCode()).isEqualTo(200);
        assertThat(get("/moss/web/assignments/" + queuedId).body())
                .contains("\"stage\":\"CANCELLED\"")
                .contains("\"cancelReason\":\"queue-cleared\"");
    }

    private void startWorkbench() throws IOException {
        startWorkbench(true);
    }

    private void startWorkbench(boolean withTurnLedger) throws IOException {
        assembly = assembly("record");
        assembly.server().start();
        control = new MossWebControl(assembly.server(), "t_default", "cli", "owner", "Owner",
                TOKEN, null, withTurnLedger ? assembly.turnLedger() : null,
                assembly.webTurns(), assembly.taskService(),
                assembly.attentionService(), assembly.resultPackService(),
                assembly.workbenchEventService(), assembly.sessionService(),
                assembly.attentionPolicyService(), assembly.promptPreferencesService(),
                assembly.notificationService(), assembly.assignmentService());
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
                ToolGuardSettings.disabled(), Map.of());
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

    private HttpResponse<String> put(String path, String body)
            throws IOException, InterruptedException {
        return http.send(request(path, "PUT", body), HttpResponse.BodyHandlers.ofString());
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
