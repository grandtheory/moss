package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.gateway.GatewayClient;
import io.github.grandtheory.moss.projectagent.gateway.GatewayTransport;
import io.github.grandtheory.moss.projectagent.health.HealthServer;

/** T1.2/T1.3/T2.3/T7.2/T8.3：fake transport 下的握手、心跳、重连、帧分发与健康端点。 */
class ProjectAgentGatewayClientTest {

    @TempDir
    Path tempDir;

    @Test
    void helloHeartbeatAndReconnectWithNewEpoch() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-alice", "secret-token-1");
        EventPublisher publisher = publisher();
        GatewayClient client = client(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(50));
        publisher.bind(client);
        try {
            client.start();
            assertThat(transport.connections).hasSize(1);
            assertThat(transport.tokens.getFirst()).isEqualTo("secret-token-1");
            transport.open(0);
            Map<String, Object> hello = transport.sent().getFirst();
            assertThat(hello).containsEntry("v", 1).containsEntry("type", "hello")
                    .containsEntry("agentId", "agent-project-alice")
                    .containsEntry("agentType", "moss.project-agent")
                    .containsEntry("protocolVersion", "v1")
                    .containsEntry("catalogVersion", "v1")
                    .containsEntry("description", "测试项目代理")
                    .containsEntry("instructions", "# 说明\n测试");
            assertThat(hello).doesNotContainKey("listed");
            Map<String, Object> summary = cast(hello.get("capabilitySummary"));
            assertThat(summary).containsEntry("project", true)
                    .containsEntry("session", true)
                    .containsEntry("todo", true)
                    .containsEntry("streaming", true);
            assertThat((List<?>) summary.get("operations")).hasSize(14);
            assertThat(cast(hello.get("capabilities"))).isEqualTo(summary);
            assertThat(cast(hello.get("metadata")))
                    .containsEntry("packageVersion", "0.1.0");
            assertThat(JsonSupport.toJson(hello)).doesNotContain("secret-token-1");

            transport.frame(0, helloAck("conn-1", 1, 50, 150));
            awaitCondition(client::isEstablished, 2000);
            assertThat(client.connectionId()).isEqualTo("conn-1");
            assertThat(client.epoch()).isEqualTo(1L);

            awaitCondition(() -> transport.sent().stream()
                    .filter(frame -> "heartbeat".equals(frame.get("type"))).count() >= 1, 2000);
            // 不回 heartbeat.ack：超过 timeout 后自动断开并以新 epoch 重连并重新 hello。
            awaitCondition(() -> transport.connections.size() >= 2, 3000);
            transport.open(1);
            transport.frame(1, helloAck("conn-2", 2, 60_000, 120_000));
            awaitCondition(() -> client.isEstablished()
                    && "conn-2".equals(client.connectionId()), 2000);
            assertThat(client.epoch()).isEqualTo(2L);
            // 旧 epoch 连接回调被 generation 过滤。
            int sentBefore = transport.sent().size();
            transport.frame(0, commandFrame("old", "conn-1", 1L, "project.list", Map.of()));
            Thread.sleep(100);
            assertThat(transport.sent()).hasSize(sentBefore);

            // 正常心跳 ack 后保持连接，不再重连。
            transport.frame(1, heartbeatAck("conn-2", 2L));
            Thread.sleep(120);
            assertThat(transport.connections).hasSize(2);
            assertThat(client.isEstablished()).isTrue();
        } finally {
            client.close();
        }
    }

    @Test
    void closeCodesControlBackoffAndFatalStop() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-retry", "secret-token-2");
        EventPublisher publisher = publisher();
        GatewayClient client = client(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40));
        publisher.bind(client);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);
            transport.closeRemote(0, 1013, "GATEWAY_RESTART");
            awaitCondition(() -> transport.connections.size() >= 2, 2000);
            transport.open(1);
            transport.frame(1, helloAck("conn-2", 2, 60_000, 120_000));
            awaitCondition(() -> client.epoch() != null && client.epoch() == 2L, 2000);
            transport.closeRemote(1, 4401, "REVOKED");
            awaitCondition(client::isFatal, 2000);
            Thread.sleep(150);
            assertThat(transport.connections).hasSize(2);
            assertThat(client.isEstablished()).isFalse();
        } finally {
            client.close();
        }

        FakeTransport unsupportedTransport = new FakeTransport();
        EventPublisher publisher2 = publisher();
        GatewayClient client2 = client(config, publisher2, unsupportedTransport,
                Duration.ofMillis(10), Duration.ofMillis(40));
        publisher2.bind(client2);
        try {
            client2.start();
            unsupportedTransport.open(0);
            unsupportedTransport.closeRemote(0, 4400, "UNSUPPORTED_PROTOCOL");
            awaitCondition(client2::isFatal, 2000);
            Thread.sleep(100);
            assertThat(unsupportedTransport.connections).hasSize(1);
        } finally {
            client2.close();
        }
    }

    @Test
    void catalogCommandAndSubscribeFrameRoutingAndHealthEndpoint() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-frames", "secret-token-3");
        EventPublisher publisher = publisher();
        GatewayClient client = client(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40));
        publisher.bind(client);
        List<Map<String, Object>> commands = new CopyOnWriteArrayList<>();
        client.setCommandHandler(commands::add);
        HealthServer health = null;
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);

            Map<String, Object> catalogRequest = baseFrame("catalog.request", "conn-1", 1L);
            catalogRequest.put("requestId", "catalog-1");
            catalogRequest.put("sourceRef", "main-agent:alice");
            transport.frame(0, catalogRequest);
            awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                    "catalog.response".equals(frame.get("type"))
                            && "catalog-1".equals(frame.get("requestId"))), 2000);
            Map<String, Object> catalogResponse = transport.sent().stream()
                    .filter(frame -> "catalog.response".equals(frame.get("type")))
                    .findFirst().orElseThrow();
            assertThat((List<?>) catalogResponse.get("operations")).hasSize(14);

            Map<String, Object> otherCatalog = baseFrame("catalog.request", "conn-1", 1L);
            otherCatalog.put("requestId", "catalog-2");
            otherCatalog.put("sourceRef", "other");
            transport.frame(0, otherCatalog);
            awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                    "catalog.response".equals(frame.get("type"))
                            && "catalog-2".equals(frame.get("requestId"))), 2000);
            Map<String, Object> otherResponse = transport.sent().stream()
                    .filter(frame -> "catalog.response".equals(frame.get("type"))
                            && "catalog-2".equals(frame.get("requestId")))
                    .findFirst().orElseThrow();
            assertThat((List<?>) otherResponse.get("operations")).hasSize(5);

            Map<String, Object> staleCatalog = baseFrame("catalog.request", "conn-1", 9L);
            staleCatalog.put("requestId", "catalog-stale");
            transport.frame(0, staleCatalog);
            awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                    "error".equals(frame.get("type"))
                            && "E_CONFLICT".equals(frame.get("code"))), 2000);

            transport.frame(0, commandFrame("cmd-1", "conn-1", 1L,
                    "project.list", Map.of()));
            awaitCondition(() -> commands.size() == 1, 2000);
            transport.frame(0, commandFrame("cmd-old", "conn-1", 7L,
                    "project.list", Map.of()));
            awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                    "error".equals(frame.get("type"))
                            && "E_CONFLICT".equals(frame.get("code"))
                            && "cmd-old".equals(frame.get("commandId"))), 2000);
            assertThat(commands).hasSize(1);

            // 健康端点：仅回环、无凭据、store/关闭状态决定 200/503。
            HealthServer healthServer = new HealthServer("agent-project-frames", 0,
                    () -> true, client, () -> false, Instant.now());
            healthServer.start();
            health = healthServer;
            int port = healthServer.boundPort();
            assertThat(port).isPositive();
            HttpResponse<String> response = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + port + "/healthz")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            Map<String, Object> body = JsonSupport.parseObject(response.body());
            assertThat(body).containsEntry("status", "UP")
                    .containsEntry("agentId", "agent-project-frames")
                    .containsEntry("gatewayConnected", true)
                    .containsEntry("connectionId", "conn-1")
                    .containsEntry("epoch", 1)
                    .containsEntry("storesOk", true);
            assertThat(response.body()).doesNotContain("secret-token-3");
            HttpResponse<String> missing = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + port + "/nope")).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(missing.statusCode()).isEqualTo(404);
            HttpResponse<String> post = HttpClient.newHttpClient().send(
                    HttpRequest.newBuilder(URI.create(
                            "http://127.0.0.1:" + port + "/healthz"))
                            .POST(HttpRequest.BodyPublishers.noBody()).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertThat(post.statusCode()).isEqualTo(405);
            healthServer.close();
            HealthServer down = new HealthServer("agent-project-frames", 0,
                    () -> false, client, () -> false, Instant.now());
            down.start();
            try {
                HttpResponse<String> downResponse = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + down.boundPort() + "/healthz"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(downResponse.statusCode()).isEqualTo(503);
                assertThat(JsonSupport.parseObject(downResponse.body()))
                        .containsEntry("status", "DOWN").containsEntry("storesOk", false);
            } finally {
                down.close();
            }
        } finally {
            if (health != null) {
                health.close();
            }
            client.close();
        }
    }

    @Test
    void missingCommandConnectionFieldsReturnValidationAnd4409IsFatal() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-check", "secret-token-4");
        EventPublisher publisher = publisher();
        GatewayClient client = client(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40));
        publisher.bind(client);
        List<Map<String, Object>> commands = new CopyOnWriteArrayList<>();
        client.setCommandHandler(commands::add);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);

            Map<String, Object> missing = commandFrame("cmd-missing-conn", "conn-1", 1L,
                    "project.list", Map.of());
            missing.remove("connectionId");
            missing.remove("epoch");
            transport.frame(0, missing);
            awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                    "error".equals(frame.get("type"))
                            && "E_VALIDATION".equals(frame.get("code"))
                            && "cmd-missing-conn".equals(frame.get("commandId"))), 2000);
            assertThat(commands).isEmpty();

            transport.closeRemote(0, 4409, "SUPERSEDED");
            awaitCondition(client::isFatal, 2000);
            Thread.sleep(150);
            assertThat(transport.connections).hasSize(1);
            assertThat(client.isEstablished()).isFalse();
        } finally {
            client.close();
        }
    }

    @Test
    void handshakeTimeoutTriggersReconnect() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-handshake", "secret-token-5");
        EventPublisher publisher = publisher();
        SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                ProjectOperationCatalog.names());
        GatewayClient client = new GatewayClient(config,
                new InstanceIdentity("t_default", "p_alice", "ws_1", "main@p_alice"),
                new CatalogResponder(policy, () -> true), publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), false, Duration.ofMillis(80));
        publisher.bind(client);
        try {
            client.start();
            transport.open(0);
            awaitCondition(() -> transport.connections.size() >= 2, 3000);
            assertThat(client.isEstablished()).isFalse();
        } finally {
            client.close();
        }
    }

    @Test
    void oversizedHelloAckConnectionIdIsRejectedAndReconnects() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-ack-cap", "secret-token-cap");
        EventPublisher publisher = publisher();
        GatewayClient client = client(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40));
        publisher.bind(client);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("c".repeat(257), 1, 60_000, 120_000));
            awaitCondition(() -> transport.connections.size() >= 2, 3000);
            assertThat(client.isEstablished()).isFalse();
        } finally {
            client.close();
        }
    }

    private static EventPublisher publisher() {
        return new EventPublisher(new WorkbenchEventService(new InMemorySessionEventStore()),
                new EventProjector(null, null));
    }

    private GatewayClient client(ProjectAgentConfig config, EventPublisher publisher,
                                 FakeTransport transport, Duration base, Duration max) {
        SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                ProjectOperationCatalog.names());
        return new GatewayClient(config,
                new InstanceIdentity("t_default", "p_alice", "ws_1", "main@p_alice"),
                new CatalogResponder(policy, () -> true), publisher, transport,
                base, max, false);
    }

    private ProjectAgentConfig config(String agentId, String token) {
        String[] args = {
                "--tenant", "t_default", "--account", "alice",
                "--tenant-name", "Default", "--account-provider", "cli",
                "--storage-root", tempDir.toString(), "--file-isolation", "off",
                "--agent-id", agentId,
                "--agent-network-ws-url", "ws://127.0.0.1:18091/ws/agent-gateway",
                "--agent-description", "测试项目代理",
                "--agent-instructions", "# 说明\n测试"
        };
        return ProjectAgentConfig.parse(args, Map.of("MOSS_PROJECT_AGENT_TOKEN", token));
    }

    private static Map<String, Object> helloAck(String connectionId, long epoch,
                                                long intervalMs, long timeoutMs) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "hello.ack");
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        frame.put("heartbeatIntervalMs", intervalMs);
        frame.put("heartbeatTimeoutMs", timeoutMs);
        frame.put("serverTime", Instant.now().toString());
        frame.put("protocolVersion", "v1");
        return frame;
    }

    private static Map<String, Object> heartbeatAck(String connectionId, long epoch) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "heartbeat.ack");
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        return frame;
    }

    private static Map<String, Object> baseFrame(String type, String connectionId,
                                                 long epoch) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", type);
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        return frame;
    }

    private static Map<String, Object> commandFrame(String commandId, String connectionId,
                                                    long epoch, String operation,
                                                    Map<String, Object> args) {
        Map<String, Object> frame = baseFrame("command", connectionId, epoch);
        frame.put("commandId", commandId);
        frame.put("sourceRef", "main-agent:alice");
        frame.put("operation", operation);
        frame.put("args", args);
        frame.put("headers", Map.of());
        return frame;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition,
                                       long timeoutMs) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (System.nanoTime() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("timed out waiting for condition");
    }

    /** 内存假 GatewayTransport：记录每条连接的帧与 token，由测试推送回调。 */
    static final class FakeTransport implements GatewayTransport {
        final List<URI> uris = new CopyOnWriteArrayList<>();
        final List<String> tokens = new CopyOnWriteArrayList<>();
        final List<Listener> listeners = new CopyOnWriteArrayList<>();
        final List<Map<String, Object>> sent = new CopyOnWriteArrayList<>();
        final List<String> raw = new CopyOnWriteArrayList<>();
        final List<List<Map<String, Object>>> perConnection = new CopyOnWriteArrayList<>();
        final List<String> connections = new CopyOnWriteArrayList<>();

        @Override
        public void connect(URI uri, String bearerToken, Listener listener) {
            uris.add(uri);
            tokens.add(bearerToken);
            listeners.add(listener);
            perConnection.add(new ArrayList<>());
            connections.add("connect-" + (connections.size() + 1));
        }

        @Override
        public void sendText(String text) {
            raw.add(text);
            Map<String, Object> frame = JsonSupport.parseObject(text);
            sent.add(frame);
            if (!perConnection.isEmpty()) {
                int last = perConnection.size() - 1;
                perConnection.get(last).add(frame);
            }
        }

        @Override
        public void close(int code, String reason) {
            // 由测试显式触发远程关闭回调；本地关闭仅记录。
        }

        List<Map<String, Object>> sent() {
            return sent;
        }

        void open(int index) {
            listeners.get(index).onOpen();
        }

        void frame(int index, Map<String, Object> frame) {
            listeners.get(index).onFrame(frame);
        }

        void closeRemote(int index, int code, String reason) {
            listeners.get(index).onClosed(code, reason);
        }

        int heartbeatCount(int index) {
            return (int) perConnection.get(index).stream()
                    .filter(frame -> "heartbeat".equals(frame.get("type")))
                    .count();
        }
    }
}
