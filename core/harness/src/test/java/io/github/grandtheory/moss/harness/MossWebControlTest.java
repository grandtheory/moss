package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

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
import io.github.grandtheory.moss.harness.fake.FakeDshMain;

/** T2/T3：Moss Web Control 的身份、会话、一轮与取消。 */
class MossWebControlTest {

    private static final String TOKEN = "test-service-token";

    @TempDir
    Path tempDir;

    private MossAssembly assembly;
    private MossWebControl control;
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

    private void start(String scenario) throws IOException {
        assembly = assembly(scenario);
        assembly.server().start();
        control = new MossWebControl(assembly.server(), "t_default", "cli", "owner", "Owner", TOKEN);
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
