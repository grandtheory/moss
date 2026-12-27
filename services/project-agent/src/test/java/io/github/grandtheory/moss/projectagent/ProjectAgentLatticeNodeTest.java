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
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import cn.grandtheory.lattice.sdk.auth.CredentialProvider;
import cn.grandtheory.lattice.sdk.node.CatalogHandler;
import cn.grandtheory.lattice.sdk.node.CommandHandler;
import cn.grandtheory.lattice.sdk.node.CommandReply;
import cn.grandtheory.lattice.sdk.node.LatticeNode;
import cn.grandtheory.lattice.sdk.node.WebSocketTransport;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.catalog.CatalogResponder;
import io.github.grandtheory.moss.projectagent.catalog.ProjectOperationCatalog;
import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.config.SourceRefPolicy;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.gateway.ProjectAgentProfile;
import io.github.grandtheory.moss.projectagent.health.HealthServer;
import io.github.grandtheory.moss.projectagent.ops.CommandDispatcher;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.ControllableTurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.Fixture;

/** T1.2/T1.3/T2.3/T7.2/T8.3：Lattice SDK Node 适配下的握手、心跳、重连、路由与健康端点。 */
class ProjectAgentLatticeNodeTest {

    @TempDir
    Path tempDir;

    @Test
    void helloHeartbeatAndReconnectWithNewEpoch() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-alice", "secret-token-1");
        EventPublisher publisher = publisher();
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(50), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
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
            assertThat(hello).doesNotContainKey("listed")
                    .containsEntry("displayName", "Project Agent · p_alice");
            assertThat((String) hello.get("runtimeRef")).startsWith("project-agent:");
            Map<String, Object> summary = cast(hello.get("capabilitySummary"));
            assertThat(summary).containsEntry("project", true)
                    .containsEntry("session", true)
                    .containsEntry("todo", true)
                    .containsEntry("streaming", true)
                    .containsEntry("domains", "project,session,todo");
            @SuppressWarnings("unchecked")
            List<String> helloOperations = (List<String>) summary.get("operations");
            assertThat(helloOperations).containsExactlyElementsOf(ProjectOperationCatalog.ORDER);
            assertThat(cast(hello.get("capabilities"))).isEqualTo(summary);
            assertThat(cast(hello.get("metadata")))
                    .containsEntry("packageVersion", "0.1.0")
                    .containsEntry("domains", "project,session,todo");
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
            awaitCondition(() -> transport.sent().stream()
                    .filter(frame -> "hello".equals(frame.get("type"))).count() >= 2, 2000);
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
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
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
            Thread.sleep(150);
            assertThat(client.isEstablished()).isFalse();
            assertThat(transport.connections).hasSize(2);
        } finally {
            client.close();
        }

        FakeTransport unsupportedTransport = new FakeTransport();
        EventPublisher publisher2 = publisher();
        LatticeNode client2 = node(config, publisher2, unsupportedTransport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher2.bind(client2::publish);
        try {
            client2.start();
            unsupportedTransport.open(0);
            unsupportedTransport.closeRemote(0, 4400, "UNSUPPORTED_PROTOCOL");
            Thread.sleep(150);
            assertThat(client2.isEstablished()).isFalse();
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
        List<Map<String, Object>> commands = new CopyOnWriteArrayList<>();
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> {
                    Map<String, Object> recorded = new LinkedHashMap<>();
                    recorded.put("commandId", request.commandId());
                    recorded.put("operation", request.operation());
                    recorded.put("sourceRef", request.sourceRef());
                    commands.add(recorded);
                    return CommandReply.success(Map.of("accepted", true));
                });
        publisher.bind(client::publish);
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

            Map<String, Object> staleSubscribe = baseFrame("subscribe", "conn-1", 9L);
            staleSubscribe.put("subscriptionId", "sub-stale");
            staleSubscribe.put("streamId", "session:s_stale");
            int errorsBeforeStaleSubscribe = (int) transport.sent().stream()
                    .filter(frame -> "error".equals(frame.get("type"))).count();
            transport.frame(0, staleSubscribe);
            awaitCondition(() -> transport.sent().stream()
                    .filter(frame -> "error".equals(frame.get("type"))).count()
                    > errorsBeforeStaleSubscribe, 2000);
            assertThat(countEvents(transport)).isZero();

            transport.frame(0, commandFrame("cmd-1", "conn-1", 1L,
                    "project.list", Map.of()));
            awaitCondition(() -> commands.size() == 1, 2000);
            awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                    "result".equals(frame.get("type"))
                            && "cmd-1".equals(frame.get("commandId"))), 2000);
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
            HealthServer closingServer = new HealthServer("agent-project-frames", 0,
                    () -> true, client, () -> true, Instant.now());
            closingServer.start();
            try {
                HttpResponse<String> closingResponse = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + closingServer.boundPort() + "/healthz"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(closingResponse.statusCode()).isEqualTo(503);
                assertThat(JsonSupport.parseObject(closingResponse.body()))
                        .containsEntry("status", "DOWN").containsEntry("storesOk", true);
            } finally {
                closingServer.close();
            }
            LatticeNode idleClient = node(config, publisher(), new FakeTransport(),
                    Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                    request -> CommandReply.success(Map.of()));
            HealthServer idleHealth = new HealthServer("agent-project-idle", 0,
                    () -> true, idleClient, () -> false, Instant.now());
            idleHealth.start();
            try {
                HttpResponse<String> idleResponse = HttpClient.newHttpClient().send(
                        HttpRequest.newBuilder(URI.create(
                                "http://127.0.0.1:" + idleHealth.boundPort() + "/healthz"))
                                .GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(idleResponse.statusCode()).isEqualTo(200);
                Map<String, Object> idleBody = JsonSupport.parseObject(idleResponse.body());
                assertThat(idleBody).containsEntry("status", "UP")
                        .containsEntry("gatewayConnected", false)
                        .containsEntry("connectionId", null)
                        .containsEntry("epoch", null);
            } finally {
                idleHealth.close();
                idleClient.close();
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
        List<Map<String, Object>> commands = new CopyOnWriteArrayList<>();
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> {
                    commands.add(Map.of("commandId", request.commandId()));
                    return CommandReply.success(Map.of());
                });
        publisher.bind(client::publish);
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
            Thread.sleep(150);
            assertThat(client.isEstablished()).isFalse();
            assertThat(transport.connections).hasSize(1);
        } finally {
            client.close();
        }
    }

    @Test
    void invalidHelloAckReconnectsAnd4403StopsReconnect() throws Exception {
        Map<String, Object> missingConnection = new LinkedHashMap<>();
        missingConnection.put("v", 1);
        missingConnection.put("type", "hello.ack");
        missingConnection.put("epoch", 1L);
        missingConnection.put("heartbeatIntervalMs", 60_000L);
        missingConnection.put("heartbeatTimeoutMs", 120_000L);
        List<Map.Entry<String, Map<String, Object>>> variants = List.of(
                Map.entry("missing-connection", missingConnection),
                Map.entry("zero-epoch", helloAck("conn-zero", 0, 60_000, 120_000)));
        for (Map.Entry<String, Map<String, Object>> variant : variants) {
            FakeTransport transport = new FakeTransport();
            ProjectAgentConfig config = config("agent-project-hello-bad-" + variant.getKey(),
                    "secret-token-bad-ack");
            EventPublisher publisher = publisher();
            LatticeNode client = node(config, publisher, transport,
                    Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                    request -> CommandReply.success(Map.of()));
            publisher.bind(client::publish);
            try {
                client.start();
                transport.open(0);
                transport.frame(0, variant.getValue());
                awaitCondition(() -> transport.connections.size() >= 2, 3000);
                assertThat(client.isEstablished()).isFalse();
            } finally {
                client.close();
            }
        }

        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-4403", "secret-token-4403");
        EventPublisher publisher = publisher();
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-4403", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);
            transport.closeRemote(0, 4403, "FORBIDDEN");
            Thread.sleep(150);
            assertThat(client.isEstablished()).isFalse();
            assertThat(transport.connections).hasSize(1);
        } finally {
            client.close();
        }
    }

    @Test
    void helloErrorUnauthorizedAndUnsupportedStopReconnect() throws Exception {
        for (String code : new String[]{"E_UNAUTHORIZED", "E_NOT_FOUND", "E_UNSUPPORTED"}) {
            FakeTransport transport = new FakeTransport();
            ProjectAgentConfig config = config("agent-project-hello-" + code.toLowerCase(),
                    "secret-token-hello");
            EventPublisher publisher = publisher();
            LatticeNode client = node(config, publisher, transport,
                    Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                    request -> CommandReply.success(Map.of()));
            publisher.bind(client::publish);
            try {
                client.start();
                transport.open(0);
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("v", 1);
                error.put("type", "error");
                error.put("code", code);
                error.put("message", "rejected");
                transport.frame(0, error);
                Thread.sleep(150);
                assertThat(client.isEstablished()).isFalse();
                assertThat(transport.connections).hasSize(1);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void handshakeTimeoutTriggersReconnect() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-handshake", "secret-token-5");
        EventPublisher publisher = publisher();
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofMillis(80),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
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
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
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

    @Test
    void publishedEventsRequireStrictAckAndResendOnReconnect() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-events", "secret-token-events");
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);

            events.append(new SessionEvent(0, "evt-1", "t_default", "p_alice", null,
                    "s_events", SessionEventType.SESSION_TITLE_CHANGED,
                    JsonSupport.toJson(Map.of("title", "t", "previousTitle", "old")),
                    Instant.now()));
            SessionEvent stored = events.findByEventId("evt-1").orElseThrow();
            publisher.onEvent(stored);
            awaitCondition(() -> countEvents(transport) == 1, 2000);
            Map<String, Object> firstEvent = events(transport).getFirst();
            assertThat(firstEvent).containsEntry("streamId", "session:s_events")
                    .containsEntry("eventId", "evt-1").containsEntry("sequence", 1)
                    .containsEntry("connectionId", "conn-1").containsEntry("epoch", 1);

            // 伪造 sequence / 负序 / 小数 / 陈旧连接代际的 event_ack 均不会清除 pending。
            Map<String, Object> forged = eventAck("session:s_events", "evt-1",
                    Long.MAX_VALUE, "conn-1", 1L);
            transport.frame(0, forged);
            transport.frame(0, eventAck("session:s_events", "evt-1", -1L, "conn-1", 1L));
            Map<String, Object> fractional = eventAck("session:s_events", "evt-1", 1L,
                    "conn-1", 1L);
            fractional.put("sequence", 1.5);
            transport.frame(0, fractional);
            Map<String, Object> stale = eventAck("session:s_events", "evt-1", 1L,
                    "conn-1", 99L);
            transport.frame(0, stale);
            Thread.sleep(50);

            // 重连后未确认事件自动补发；断线期间产生的新事件进入 pending 并在旧事件之后。
            transport.closeRemote(0, 1013, "GATEWAY_RESTART");
            awaitCondition(() -> transport.connections.size() >= 2, 2000);
            events.append(new SessionEvent(0, "evt-2", "t_default", "p_alice", null,
                    "s_events", SessionEventType.SESSION_TITLE_CHANGED,
                    JsonSupport.toJson(Map.of("title", "t2", "previousTitle", "t")),
                    Instant.now()));
            publisher.onEvent(events.findByEventId("evt-2").orElseThrow());
            transport.open(1);
            transport.frame(1, helloAck("conn-2", 2, 60_000, 120_000));
            awaitCondition(() -> "conn-2".equals(client.connectionId()), 2000);
            awaitCondition(() -> countEvents(transport) == 3, 2000);
            assertThat(events(transport).subList(1, 3))
                    .extracting(frame -> frame.get("eventId"), frame -> frame.get("sequence"))
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("evt-1", 1),
                            org.assertj.core.groups.Tuple.tuple("evt-2", 2));

            // 严格匹配当前代际的 event_ack 才清除 pending；之后重连不再补发。
            transport.frame(1, eventAck("session:s_events", "evt-1", 1L, "conn-2", 2L));
            transport.frame(1, eventAck("session:s_events", "evt-2", 2L, "conn-2", 2L));
            Thread.sleep(50);
            transport.closeRemote(1, 1013, "GATEWAY_RESTART");
            awaitCondition(() -> transport.connections.size() >= 3, 2000);
            transport.open(2);
            transport.frame(2, helloAck("conn-3", 3, 60_000, 120_000));
            awaitCondition(() -> "conn-3".equals(client.connectionId()), 2000);
            Thread.sleep(100);
            assertThat(countEvents(transport)).isEqualTo(3);
        } finally {
            client.close();
        }
    }

    @Test
    void subscribeFrameReplaysThroughPublishAndCancelStopsOnUnsubscribe() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-replay", "secret-token-replay");
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        events.append(new SessionEvent(0, "evt-r1", "t_default", "p_alice", null,
                "s_replay_node", SessionEventType.SESSION_TITLE_CHANGED,
                JsonSupport.toJson(Map.of("title", "t", "previousTitle", "old")),
                Instant.now()));
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                request -> CommandReply.success(Map.of()));
        publisher.bind(client::publish);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);

            Map<String, Object> subscribe = baseFrame("subscribe", "conn-1", 1L);
            subscribe.put("subscriptionId", "sub-1");
            subscribe.put("streamId", "session:s_replay_node");
            subscribe.put("sinceSeq", 0L);
            transport.frame(0, subscribe);
            awaitCondition(() -> countEvents(transport) == 1, 2000);
            assertThat(events(transport).getFirst())
                    .containsEntry("eventId", "evt-r1").containsEntry("sequence", 1);

            // 取消订阅后再次 subscribe 历史不重复，实时事件仍可发布。
            Map<String, Object> unsubscribe = baseFrame("unsubscribe", "conn-1", 1L);
            unsubscribe.put("subscriptionId", "sub-1");
            transport.frame(0, unsubscribe);
            events.append(new SessionEvent(0, "evt-r2", "t_default", "p_alice", null,
                    "s_replay_node", SessionEventType.SESSION_TITLE_CHANGED,
                    JsonSupport.toJson(Map.of("title", "t2", "previousTitle", "t")),
                    Instant.now()));
            publisher.onEvent(events.findByEventId("evt-r2").orElseThrow());
            awaitCondition(() -> countEvents(transport) == 2, 2000);
            assertThat(events(transport).getLast())
                    .containsEntry("eventId", "evt-r2").containsEntry("sequence", 2);
        } finally {
            client.close();
        }
    }

    @Test
    void sdkRealDispatcherCatalogUnavailableEnvelopeAndMalformedFrames() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("sdk-dispatch"),
                "happy", executor)) {
            FakeTransport transport = new FakeTransport();
            ProjectAgentConfig config = config("agent-project-sdk-dispatch",
                    "secret-token-sdk-dispatch");
            SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                    ProjectOperationCatalog.names());
            AtomicBoolean catalogAvailable = new AtomicBoolean(true);
            CommandDispatcher dispatcher = new CommandDispatcher(policy, f.operations,
                    Clock.system());
            LatticeNode client = node(config, f.publisher, transport,
                    Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                    new CatalogResponder(policy, catalogAvailable::get), dispatcher, 10_000);
            f.publisher.bind(client::publish);
            try {
                client.start();
                transport.open(0);
                transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
                awaitCondition(client::isEstablished, 2000);

                Map<String, Object> catalog = baseFrame("catalog.request", "conn-1", 1L);
                catalog.put("requestId", "catalog-ok");
                catalog.put("sourceRef", "main-agent:alice");
                transport.frame(0, catalog);
                awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                        "catalog.response".equals(frame.get("type"))
                                && "catalog-ok".equals(frame.get("requestId"))), 2000);
                Map<String, Object> okResponse = transport.sent().stream()
                        .filter(frame -> "catalog.response".equals(frame.get("type"))
                                && "catalog-ok".equals(frame.get("requestId")))
                        .findFirst().orElseThrow();
                assertThat(okResponse).containsEntry("connectionId", "conn-1")
                        .containsEntry("epoch", 1);
                assertThat((List<?>) okResponse.get("operations")).hasSize(14);

                catalogAvailable.set(false);
                Map<String, Object> unavailable = baseFrame("catalog.request", "conn-1", 1L);
                unavailable.put("requestId", "catalog-down");
                unavailable.put("sourceRef", "main-agent:alice");
                transport.frame(0, unavailable);
                awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                        "catalog.response".equals(frame.get("type"))
                                && "catalog-down".equals(frame.get("requestId"))), 2000);
                Map<String, Object> downResponse = transport.sent().stream()
                        .filter(frame -> "catalog.response".equals(frame.get("type"))
                                && "catalog-down".equals(frame.get("requestId")))
                        .findFirst().orElseThrow();
                assertThat(downResponse).containsEntry("connectionId", "conn-1")
                        .containsEntry("epoch", 1);
                assertThat((List<?>) downResponse.get("operations")).isEmpty();
                assertThat(cast(downResponse.get("error")))
                        .containsEntry("code", "E_UNAVAILABLE")
                        .containsEntry("message", "operation catalog unavailable");

                Map<String, Object> noRequestId = baseFrame("catalog.request", "conn-1", 1L);
                transport.frame(0, noRequestId);
                awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                        "error".equals(frame.get("type"))
                                && "E_VALIDATION".equals(frame.get("code"))
                                && String.valueOf(frame.get("message")).contains("requestId")),
                        2000);

                Map<String, Object> badDeadline = commandFrame("cmd-bad-deadline",
                        "conn-1", 1L, "project.list", Map.of(),
                        "main-agent:alice", null);
                badDeadline.put("deadlineAt", "not-an-instant");
                transport.frame(0, badDeadline);
                awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                        "error".equals(frame.get("type"))
                                && "E_VALIDATION".equals(frame.get("code"))
                                && "cmd-bad-deadline".equals(frame.get("commandId"))), 2000);
                assertThat(countFrames(transport, "ack", "cmd-bad-deadline")).isZero();
                assertThat(countFrames(transport, "result", "cmd-bad-deadline")).isZero();

                Map<String, Object> badHeaders = commandFrame("cmd-bad-headers",
                        "conn-1", 1L, "project.list", Map.of(),
                        "main-agent:alice", null);
                badHeaders.put("headers", List.of("not-object"));
                transport.frame(0, badHeaders);
                awaitCondition(() -> transport.sent().stream().anyMatch(frame ->
                        "error".equals(frame.get("type"))
                                && "E_VALIDATION".equals(frame.get("code"))
                                && "cmd-bad-headers".equals(frame.get("commandId"))), 2000);
                assertThat(countFrames(transport, "ack", "cmd-bad-headers")).isZero();

                transport.frame(0, commandFrame("cmd-real-create", "conn-1", 1L,
                        "project.create", Map.of("title", "SDK 真实调度项目"),
                        "main-agent:alice", "corr-real"));
                awaitCondition(() -> countFrames(transport, "result", "cmd-real-create") == 1,
                        3000);
                List<Map<String, Object>> sent = transport.sent();
                int createAck = indexOfFrame(sent, "ack", "cmd-real-create");
                int createResult = indexOfFrame(sent, "result", "cmd-real-create");
                assertThat(createAck).isGreaterThanOrEqualTo(0).isLessThan(createResult);
                assertThat(sent.get(createAck)).containsEntry("accepted", true);
                Map<String, Object> createdFrame = sent.get(createResult);
                assertThat(createdFrame).doesNotContainKey("error")
                        .containsEntry("connectionId", "conn-1").containsEntry("epoch", 1);
                Map<String, Object> createdBody = cast(createdFrame.get("result"));
                assertThat(createdBody).containsEntry("accepted", true)
                        .containsEntry("correlationId", "corr-real");
                assertThat(cast(createdBody.get("result"))).containsKey("projectId");

                transport.frame(0, commandFrame("cmd-real-forbidden", "conn-1", 1L,
                        "project.create", Map.of("title", "越权项目"),
                        "other", "corr-forbidden"));
                awaitCondition(() -> countFrames(transport, "result", "cmd-real-forbidden") == 1,
                        3000);
                sent = transport.sent();
                int forbiddenAck = indexOfFrame(sent, "ack", "cmd-real-forbidden");
                int forbiddenResult = indexOfFrame(sent, "result", "cmd-real-forbidden");
                assertThat(forbiddenAck).isGreaterThanOrEqualTo(0)
                        .isLessThan(forbiddenResult);
                Map<String, Object> forbiddenFrame = sent.get(forbiddenResult);
                assertThat(cast(forbiddenFrame.get("error")))
                        .containsEntry("code", "E_FORBIDDEN")
                        .containsEntry("retryable", false);
                Map<String, Object> forbiddenBody = cast(forbiddenFrame.get("result"));
                assertThat(forbiddenBody).containsEntry("accepted", false);
                assertThat(cast(forbiddenBody.get("error")))
                        .containsEntry("code", "E_FORBIDDEN")
                        .containsEntry("retryable", false);
                assertThat(cast(forbiddenBody.get("error")).get("message")).isNotNull();
            } finally {
                client.close();
            }
        }
    }

    @Test
    void sdkRealDispatcherAfterResultOrderAndDuplicateDecisions() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        executor.acceptBeforeBlock = false;
        executor.autoComplete = false;
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("sdk-turns"),
                "happy", executor)) {
            Fixture fixture = f;
            String projectId = (String) cast(cast(fixture.invoke("project.create",
                    Map.of("title", "SDK 轮次项目")).payload())).get("projectId");
            String sessionId = (String) cast(cast(fixture.invoke("session.create",
                    Map.of("projectId", projectId)).payload())).get("sessionId");
            FakeTransport transport = new FakeTransport();
            ProjectAgentConfig config = config("agent-project-sdk-turns",
                    "secret-token-sdk-turns");
            SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                    ProjectOperationCatalog.names());
            CommandDispatcher dispatcher = new CommandDispatcher(policy, f.operations,
                    Clock.system());
            LatticeNode client = node(config, f.publisher, transport,
                    Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                    new CatalogResponder(policy, () -> true), dispatcher, 10_000);
            f.publisher.bind(client::publish);
            try {
                client.start();
                transport.open(0);
                transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
                awaitCondition(client::isEstablished, 2000);

                Map<String, Object> append = commandFrame("cmd-append", "conn-1", 1L,
                        "session.message.append",
                        Map.of("sessionId", sessionId, "message", "hello",
                                "requestId", "req-sdk-1"),
                        "main-agent:alice", "corr-msg");
                transport.frame(0, append);
                awaitCondition(() -> countFrames(transport, "ack", "cmd-append") == 1, 2000);
                ControllableTurnExecutor.Call call = executor.awaitCall(0, 3000);
                // 执行中（受理前）重投：SDK beforeAck 返回 ackOnly，只重发 ack 不重复执行。
                transport.frame(0, append);
                awaitCondition(() -> countFrames(transport, "ack", "cmd-append") == 2, 2000);
                assertThat(countFrames(transport, "result", "cmd-append")).isZero();
                assertThat(executor.calls).hasSize(1);

                call.accept();
                awaitCondition(() -> countFrames(transport, "result", "cmd-append") == 1, 3000);
                Map<String, Object> resultFrame = transport.sent().stream()
                        .filter(frame -> "result".equals(frame.get("type"))
                                && "cmd-append".equals(frame.get("commandId")))
                        .findFirst().orElseThrow();
                Map<String, Object> body = cast(resultFrame.get("result"));
                assertThat(body).containsEntry("accepted", true).containsEntry("correlationId", "corr-msg");
                String turnId = (String) cast(body.get("result")).get("turnId");
                assertThat(turnId).startsWith("turn_");

                awaitCondition(() -> eventTypes(transport).contains("message.appended")
                        && eventTypes(transport).contains("turn.started"), 3000);
                List<Map<String, Object>> sent = transport.sent();
                int resultIndex = indexOfFrame(sent, "result", "cmd-append");
                int appendedIndex = indexOfEvent(sent, "message.appended");
                int startedIndex = indexOfEvent(sent, "turn.started");
                assertThat(resultIndex).isGreaterThanOrEqualTo(0)
                        .isLessThan(appendedIndex);
                assertThat(appendedIndex).isLessThan(startedIndex);

                call.complete("done");
                awaitCondition(() -> eventTypes(transport).contains("turn.ended"), 3000);
                assertThat(executor.calls).hasSize(1);

                // 终态重投：只重发缓存 result（无 ack），不重复执行/不重复事件。
                int ackBefore = countFrames(transport, "ack", "cmd-append");
                int appendedBefore = (int) eventTypes(transport).stream()
                        .filter("message.appended"::equals).count();
                transport.frame(0, append);
                awaitCondition(() -> countFrames(transport, "result", "cmd-append") == 2, 3000);
                assertThat(countFrames(transport, "ack", "cmd-append")).isEqualTo(ackBefore);
                assertThat(executor.calls).hasSize(1);
                assertThat(eventTypes(transport).stream()
                        .filter("message.appended"::equals).count()).isEqualTo(appendedBefore);
                Map<String, Object> replayFrame = transport.sent().stream()
                        .filter(frame -> "result".equals(frame.get("type"))
                                && "cmd-append".equals(frame.get("commandId")))
                        .reduce((first, last) -> last).orElseThrow();
                assertThat(cast(replayFrame.get("result"))).isEqualTo(body);
            } finally {
                client.close();
            }
        }
    }

    @Test
    void sdkPendingBufferHonorsMaxBufferedEventsBoundary() throws Exception {
        FakeTransport transport = new FakeTransport();
        ProjectAgentConfig config = config("agent-project-sdk-buffer",
                "secret-token-sdk-buffer");
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        LatticeNode client = node(config, publisher, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), Duration.ofSeconds(5),
                new CatalogResponder(SourceRefPolicy.parse("main-agent:alice", null,
                        ProjectOperationCatalog.names()), () -> true),
                request -> CommandReply.success(Map.of()), 2);
        publisher.bind(client::publish);
        try {
            client.start();
            transport.open(0);
            transport.frame(0, helloAck("conn-1", 1, 60_000, 120_000));
            awaitCondition(client::isEstablished, 2000);
            for (int i = 1; i <= 3; i++) {
                events.append(new SessionEvent(0, "evt-buf-" + i, "t_default", "p_alice", null,
                        "s_buffer", SessionEventType.SESSION_TITLE_CHANGED,
                        JsonSupport.toJson(Map.of("title", "t" + i, "previousTitle", "old")),
                        Instant.now()));
                publisher.onEvent(events.findByEventId("evt-buf-" + i).orElseThrow());
            }
            awaitCondition(() -> countEvents(transport) == 3, 2000);
            transport.closeRemote(0, 1013, "GATEWAY_RESTART");
            awaitCondition(() -> transport.connections.size() >= 2, 2000);
            transport.open(1);
            transport.frame(1, helloAck("conn-2", 2, 60_000, 120_000));
            awaitCondition(() -> "conn-2".equals(client.connectionId()), 2000);
            awaitCondition(() -> countEvents(transport) == 5, 2000);
            assertThat(events(transport).subList(3, 5))
                    .extracting(frame -> frame.get("sequence"))
                    .containsExactly(2, 3);
        } finally {
            client.close();
        }
    }

    private static List<String> eventTypes(FakeTransport transport) {
        return events(transport).stream()
                .map(frame -> String.valueOf(cast(frame.get("payload")).get("type")))
                .toList();
    }

    private static int indexOfEvent(List<Map<String, Object>> frames, String type) {
        for (int i = 0; i < frames.size(); i++) {
            Map<String, Object> frame = frames.get(i);
            if ("event".equals(frame.get("type"))
                    && type.equals(cast(frame.get("payload")).get("type"))) {
                return i;
            }
        }
        return -1;
    }

    private static List<Map<String, Object>> events(FakeTransport transport) {
        return transport.sent().stream()
                .filter(frame -> "event".equals(frame.get("type")))
                .toList();
    }

    private static int countEvents(FakeTransport transport) {
        return events(transport).size();
    }

    private static EventPublisher publisher() {
        return new EventPublisher(new WorkbenchEventService(new InMemorySessionEventStore()),
                new EventProjector(null, null));
    }

    private LatticeNode node(ProjectAgentConfig config, EventPublisher publisher,
                             FakeTransport transport, Duration base, Duration max,
                             Duration handshakeTimeout, CommandHandler handler) {
        SourceRefPolicy policy = SourceRefPolicy.parse("main-agent:alice", null,
                ProjectOperationCatalog.names());
        return node(config, publisher, transport, base, max, handshakeTimeout,
                new CatalogResponder(policy, () -> true), handler, 10_000);
    }

    private LatticeNode node(ProjectAgentConfig config, EventPublisher publisher,
                             FakeTransport transport, Duration base, Duration max,
                             Duration handshakeTimeout, CatalogHandler catalogHandler,
                             CommandHandler handler, int maxBufferedEvents) {
        return LatticeNode.builder()
                .gatewayUrl(config.gatewayUrl())
                .credential(CredentialProvider.staticToken(config.agentToken()))
                .profile(ProjectAgentProfile.build(config,
                        new InstanceIdentity("t_default", "p_alice", "ws_1",
                                "main@p_alice")))
                .catalogHandler(catalogHandler)
                .commandHandler(handler)
                .eventReplayHandler(publisher)
                .transport(transport)
                .reconnect(base, max, false)
                .handshakeTimeout(handshakeTimeout)
                .maxBufferedEvents(maxBufferedEvents)
                .build();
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

    private static Map<String, Object> eventAck(String streamId, String eventId,
                                                long sequence, String connectionId,
                                                long epoch) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "event_ack");
        frame.put("streamId", streamId);
        frame.put("eventId", eventId);
        frame.put("sequence", sequence);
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

    private static Map<String, Object> commandFrame(String commandId, String connectionId,
                                                    long epoch, String operation,
                                                    Map<String, Object> args,
                                                    String sourceRef, String correlationId) {
        Map<String, Object> frame = baseFrame("command", connectionId, epoch);
        frame.put("commandId", commandId);
        if (correlationId != null) {
            frame.put("correlationId", correlationId);
        }
        frame.put("sourceRef", sourceRef);
        frame.put("operation", operation);
        frame.put("args", args);
        frame.put("headers", Map.of());
        return frame;
    }

    private static int indexOfFrame(List<Map<String, Object>> frames, String type,
                                    String commandId) {
        for (int i = 0; i < frames.size(); i++) {
            Map<String, Object> frame = frames.get(i);
            if (type.equals(frame.get("type"))
                    && (commandId == null || commandId.equals(frame.get("commandId")))) {
                return i;
            }
        }
        return -1;
    }

    private static int countFrames(FakeTransport transport, String type, String commandId) {
        return (int) transport.sent().stream()
                .filter(frame -> type.equals(frame.get("type"))
                        && (commandId == null || commandId.equals(frame.get("commandId"))))
                .count();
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

    /** 内存假 SDK WebSocketTransport：记录每条连接的帧与 token，由测试推送回调。 */
    static final class FakeTransport implements WebSocketTransport {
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
            listeners.get(index).onText(JsonSupport.toJson(frame));
        }

        void closeRemote(int index, int code, String reason) {
            listeners.get(index).onClose(code, reason);
        }

        int heartbeatCount(int index) {
            return (int) perConnection.get(index).stream()
                    .filter(frame -> "heartbeat".equals(frame.get("type")))
                    .count();
        }
    }
}
