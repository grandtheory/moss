package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.toolguard.ApprovalPort;
import io.github.grandtheory.moss.application.toolguard.IssuedCredential;
import io.github.grandtheory.moss.application.toolguard.ToolApprovalDraft;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorization;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorizationDraft;
import io.github.grandtheory.moss.application.toolguard.ToolGuardService;
import io.github.grandtheory.moss.application.toolguard.ToolGuardStore;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.harness.memory.InMemoryToolGuardStore;
import io.github.grandtheory.moss.harness.memory.InMemoryToolPermissionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTurnLedger;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

/** T6：回环端点认证、session 绑定与状态码映射。 */
class ToolGuardHttpServerTest {

    @TempDir
    Path tempDir;

    private final InMemoryToolPermissionStore permissions = new InMemoryToolPermissionStore();
    private final InMemoryToolGuardStore store = new InMemoryToolGuardStore();
    private final InMemoryTurnLedger turns = new InMemoryTurnLedger();
    private final FixedClock clock = new FixedClock(java.time.Instant.parse("2026-12-02T00:00:00Z"));
    private final SequentialIdGenerator ids = new SequentialIdGenerator();
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private ToolGuardTokenRegistry tokens;
    private ToolGuardHttpServer server;
    private String baseUrl;
    private String token;

    @BeforeEach
    void setUp() throws Exception {
        Path root = tempDir.resolve("principal").toAbsolutePath();
        Files.createDirectories(root.resolve("workspace"));
        Files.writeString(root.resolve("workspace/a.txt"), "hello");
        permissions.grantRole("t_default", "p_a", "member");
        permissions.grantTool("t_default", "p_a", "read", ToolRisk.READ);
        permissions.grantTool("t_default", "p_a", "cross.session.read", ToolRisk.INTERNAL);
        turns.begin("s_a", "t_1");

        ToolGuardService service = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, store, turns, (resource, tenant) -> true, ApprovalPort.NOOP,
                clock, ids, Duration.ofMinutes(5), "p_admin");
        tokens = new ToolGuardTokenRegistry();
        server = new ToolGuardHttpServer(service, tokens);
        server.start();
        IssuedCredential credential = tokens.issue("s_a", location(),
                TestAgentRuntimes.config()).orElseThrow();
        baseUrl = credential.baseUrl();
        token = credential.token();
        assertThat(baseUrl).startsWith("http://127.0.0.1:");
    }

    @AfterEach
    void tearDown() {
        server.close();
    }

    @Test
    void rejectsMissingOrUnknownToken() throws Exception {
        assertThat(post(null, "/moss/tools/authorize", authorizeBody("s_a")).statusCode())
                .isEqualTo(401);
        assertThat(post("not-a-token", "/moss/tools/authorize", authorizeBody("s_a")).statusCode())
                .isEqualTo(401);
    }

    @Test
    void rejectsSessionOutsideTokenBinding() throws Exception {
        HttpResponse<String> response =
                post(token, "/moss/tools/authorize", authorizeBody("s_b"));
        assertThat(response.statusCode()).isEqualTo(403);
        assertThat(body(response).get("reason").asText()).isEqualTo("E_TOKEN_MISMATCH");
    }

    @Test
    void allowThenDispatchIsSingleUse() throws Exception {
        HttpResponse<String> asked =
                post(token, "/moss/tools/authorize", authorizeBody("s_a"));
        assertThat(asked.statusCode()).isEqualTo(200);
        JsonNode decision = body(asked);
        assertThat(decision.get("decision").asText()).isEqualTo("allow");
        String authorizationId = decision.get("authorizationId").asText();

        String dispatchedBody = """
                {"authorizationId":"%s","toolCallId":"call_1"}
                """.formatted(authorizationId);
        assertThat(post(token, "/moss/tools/dispatched", dispatchedBody).statusCode())
                .isEqualTo(200);
        HttpResponse<String> twice =
                post(token, "/moss/tools/dispatched", dispatchedBody);
        assertThat(twice.statusCode()).isEqualTo(409);
        assertThat(body(twice).get("reason").asText()).isEqualTo("E_ALREADY_DISPATCHED");
    }

    @Test
    void crossApprovalReturnsIdAndPendingStatus() throws Exception {
        String body = """
                {"sessionId":"s_a","toolCallId":"call_2","tool":"cross.session.read",
                 "resource":{"ownerPrincipalId":"p_b","kind":"SESSION","id":"s_b"}}
                """;
        HttpResponse<String> asked = post(token, "/moss/tools/authorize", body);
        assertThat(asked.statusCode()).isEqualTo(200);
        JsonNode decision = body(asked);
        assertThat(decision.get("decision").asText()).isEqualTo("ask");
        String approvalId = decision.get("approvalId").asText();

        HttpResponse<String> status =
                get(token, "/moss/tools/approvals/" + approvalId);
        assertThat(status.statusCode()).isEqualTo(200);
        assertThat(body(status).get("state").asText()).isEqualTo("pending");

        assertThat(get(token, "/moss/tools/approvals/ap_missing").statusCode())
                .isEqualTo(404);
    }

    @Test
    void rejectsBadBodyAndWrongMethod() throws Exception {
        assertThat(post(token, "/moss/tools/authorize", "{\"sessionId\":\"s_a\"}")
                .statusCode()).isEqualTo(400);
        assertThat(post(token, "/moss/tools/authorize", "not-json").statusCode())
                .isEqualTo(400);
        assertThat(post(token, "/moss/tools/authorize", "x".repeat(64 * 1024 + 1))
                .statusCode()).isEqualTo(400);
        assertThat(get(token, "/moss/tools/authorize").statusCode()).isEqualTo(405);
        assertThat(get(token, "/moss/tools/unknown").statusCode()).isEqualTo(404);
    }

    @Test
    void auditFailureReturnsDenyOverHttp() throws Exception {
        ToolGuardStore failing = new InMemoryToolGuardStore() {
            @Override
            public ToolAuthorization record(ToolAuthorizationDraft draft,
                                            ToolApprovalDraft approvalOrNull) {
                throw new IllegalStateException("audit down");
            }
        };
        ToolGuardService service = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, failing, turns, (resource, tenant) -> true, ApprovalPort.NOOP,
                clock, ids, Duration.ofMinutes(5), "p_admin");
        ToolGuardTokenRegistry failingTokens = new ToolGuardTokenRegistry();
        ToolGuardHttpServer failingServer = new ToolGuardHttpServer(service, failingTokens);
        failingServer.start();
        try {
            IssuedCredential credential = failingTokens.issue("s_a", location(),
                    TestAgentRuntimes.config()).orElseThrow();
            HttpResponse<String> response = post(credential.baseUrl(), credential.token(),
                    "/moss/tools/authorize", authorizeBody("s_a"));

            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(body(response).get("decision").asText()).isEqualTo("deny");
            assertThat(body(response).get("reason").asText())
                    .isEqualTo("E_AUDIT_UNAVAILABLE");
        } finally {
            failingServer.close();
        }
    }

    @Test
    void closedServerRejectsRequests() {
        server.close();

        assertThatThrownBy(() -> post(token, "/moss/tools/authorize", authorizeBody("s_a")))
                .isInstanceOf(IOException.class);
    }

    private String authorizeBody(String sessionId) {
        return """
                {"sessionId":"%s","toolCallId":"call_1","tool":"read","path":"a.txt"}
                """.formatted(sessionId);
    }

    private HttpResponse<String> post(String bearer, String path, String json) throws Exception {
        return post(baseUrl, bearer, path, json);
    }

    private HttpResponse<String> post(String url, String bearer, String path, String json)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url + path))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(json));
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        return client().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> get(String bearer, String path) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl + path)).GET();
        if (bearer != null) {
            builder.header("Authorization", "Bearer " + bearer);
        }
        return client().send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    /** 每个请求单独建客户端，避免 keep-alive 复用掩盖 handler 关闭连接的时机。 */
    private HttpClient client() {
        return HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build();
    }

    private RuntimeLocation location() {
        Path root = tempDir.resolve("principal").toAbsolutePath();
        return new RuntimeLocation(
                "t_default", "p_a", "ws_a", 30000, root,
                root.resolve("workspace"), root.resolve("sessions"), root.resolve("tmp"),
                root.resolve("home"), root.resolve(".dsh-home"), root.resolve("patch.yml"));
    }

    private JsonNode body(HttpResponse<String> response) {
        return mapper.readTree(response.body());
    }
}
