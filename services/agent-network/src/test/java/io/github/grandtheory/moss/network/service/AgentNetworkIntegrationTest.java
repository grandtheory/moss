package io.github.grandtheory.moss.network.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.fail;

import io.github.grandtheory.moss.network.service.adapter.postgres.AgentNetworkDatabase;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentNetworkIntegrationTest {
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));
    private static final String ADMIN_TOKEN = "test-admin";
    private static final String GATEWAY_ID = "it-gateway";
    private static final JsonMapper MAPPER = JsonMapper.shared();

    static {
        POSTGRES.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("moss.agent-network.db.url", POSTGRES::getJdbcUrl);
        registry.add("moss.agent-network.db.username", POSTGRES::getUsername);
        registry.add("moss.agent-network.db.password", POSTGRES::getPassword);
        registry.add("moss.agent-network.admin-token", () -> ADMIN_TOKEN);
        registry.add("moss.agent-network.caller-tokens[token-a]", () -> "caller-a");
        registry.add("moss.agent-network.caller-tokens[token-b]", () -> "caller-b");
        registry.add("moss.agent-network.allow-anonymous-callers", () -> "true");
        registry.add("moss.agent-network.gateway-id", () -> GATEWAY_ID);
        registry.add("moss.agent-network.heartbeat-interval-ms", () -> "500");
        registry.add("moss.agent-network.heartbeat-timeout-ms", () -> "2000");
        registry.add("moss.agent-network.heartbeat-sweep-ms", () -> "200");
        registry.add("moss.agent-network.command-timeout-ms", () -> "3000");
    }

    @LocalServerPort
    int port;
    @Autowired
    AgentNetworkDatabase database;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void healthAdminAuthAndInvalidCallerToken() throws Exception {
        HttpResponse<String> health = send("GET", "/actuator/health", null, Map.of());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).contains("\"status\":\"UP\"");
        HttpResponse<String> readiness = send("GET", "/actuator/health/readiness", null, Map.of());
        assertThat(readiness.statusCode()).isEqualTo(200);
        assertThat(readiness.body()).contains("\"status\":\"UP\"");

        HttpResponse<String> noAdmin = send("GET", "/api/v1/admin/gateways", null, Map.of());
        assertThat(noAdmin.statusCode()).isEqualTo(401);
        HttpResponse<String> gateways = send("GET", "/api/v1/admin/gateways", null, adminHeaders());
        assertThat(gateways.statusCode()).isEqualTo(200);
        assertThat(gateways.body()).contains(GATEWAY_ID);
        assertThat(database.jdbc().queryForObject("""
                SELECT COUNT(*) FROM agent_audit WHERE action = 'GATEWAY_REGISTER' AND gateway_id = ?
                """, Integer.class, GATEWAY_ID)).isGreaterThan(0);

        HttpResponse<String> invalidCaller = send("GET", "/api/v1/agents", null,
                Map.of("Authorization", "Bearer not-a-valid-token"));
        assertThat(invalidCaller.statusCode()).isEqualTo(401);
        assertThat(invalidCaller.body()).contains("E_UNAUTHORIZED");
    }

    @Test
    void wssRegistrationHeartbeatDerivedHealthAndDisconnect() throws Exception {
        Agent agent = createAgent(true);
        assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("OFFLINE");

        try (AgentSocket socket = connect(agent.token())) {
            Map<String, Object> ack = socket.hello(agent.id());
            assertThat(ack.get("type")).isEqualTo("hello.ack");
            assertThat(((Number) ack.get("epoch")).longValue()).isEqualTo(1L);
            assertThat(ack.get("connectionId")).isNotNull();

            assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("ONLINE");
            Map<String, Object> topology = jsonMap(send("GET", "/api/v1/topology", null, Map.of()));
            List<Map<String, Object>> nodes = listOfMaps(topology.get("nodes"));
            assertThat(nodes).anySatisfy(node -> {
                assertThat(node.get("agentId")).isEqualTo(agent.id());
                assertThat(node.get("health")).isEqualTo("ONLINE");
                assertThat(node.get("agentType")).isEqualTo("test.type");
                assertThat(node.get("runtimeRef")).isEqualTo("host-1:runtime-7");
                assertThat(map(node.get("metadata"))).containsEntry("owner", "opaque-value");
            });

            String updatedBefore = database.jdbc().queryForObject(
                    "SELECT updated_at::text FROM agent_instances WHERE agent_id = ?", String.class, agent.id());
            socket.send(map("v", 1, "type", "heartbeat", "connectionId", socket.connectionId,
                    "epoch", socket.epoch));
            Map<String, Object> heartbeatAck = socket.nextFrame();
            assertThat(heartbeatAck.get("type")).isEqualTo("heartbeat.ack");
            Thread.sleep(150);
            String updatedAfter = database.jdbc().queryForObject(
                    "SELECT updated_at::text FROM agent_instances WHERE agent_id = ?", String.class, agent.id());
            assertThat(updatedAfter).isEqualTo(updatedBefore);
            assertThat(database.jdbc().queryForObject(
                    "SELECT COUNT(*) FROM agent_connections WHERE agent_id = ?", Integer.class, agent.id()))
                    .isEqualTo(1);
            assertThat(database.jdbc().queryForObject(
                    "SELECT COUNT(*) FROM agent_connections WHERE agent_id = ? AND disconnected_at IS NULL",
                    Integer.class, agent.id())).isEqualTo(1);
        }
        waitUntil(() -> "OFFLINE".equals(healthOf(agent.id())));
        assertThat(database.jdbc().queryForObject(
                "SELECT state FROM agent_connections WHERE agent_id = ? ORDER BY epoch DESC LIMIT 1",
                String.class, agent.id())).isEqualTo("CLOSED");
        assertThat(database.jdbc().queryForObject(
                "SELECT COUNT(*) FROM agent_audit WHERE agent_id = ? AND action = 'CONNECT'",
                Integer.class, agent.id())).isEqualTo(1);
        waitUntil(() -> database.jdbc().queryForObject("""
                SELECT COUNT(*) FROM agent_audit
                WHERE agent_id = ? AND action = 'DISCONNECT' AND reason = 'RUNTIME_STOPPED'
                """, Integer.class, agent.id()) == 1);
    }

    @Test
    void httpCommandAckResultEventAndIdempotency() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            String idempotencyKey = "idem-" + UUID.randomUUID();
            String correlationId = "corr-" + UUID.randomUUID();
            Map<String, Object> commandBody = map("operation", "op.create",
                    "args", map("x", 1), "headers", map("token", "secret-opaque"),
                    "idempotencyKey", idempotencyKey, "correlationId", correlationId);
            CompletableFuture<HttpResponse<String>> future = submitAsync(agent.id(), commandBody);

            Map<String, Object> commandFrame = socket.nextFrame();
            assertThat(commandFrame.get("type")).isEqualTo("command");
            assertThat(commandFrame.get("operation")).isEqualTo("op.create");
            assertThat(map(commandFrame.get("args"))).containsEntry("x", 1);
            assertThat(map(commandFrame.get("headers"))).containsEntry("token", "secret-opaque");
            assertThat(commandFrame.get("sourceRef")).isEqualTo("anonymous");
            assertThat(commandFrame.get("sourceAgentId")).isNull();
            String commandId = (String) commandFrame.get("commandId");
            assertThat(commandFrame.get("connectionId")).isEqualTo(socket.connectionId);
            assertThat(((Number) commandFrame.get("epoch")).longValue()).isEqualTo(socket.epoch);

            socket.send(map("v", 1, "type", "ack", "commandId", commandId, "connectionId", socket.connectionId,
                    "epoch", socket.epoch, "accepted", true));
            socket.send(map("v", 1, "type", "result", "commandId", commandId, "resultId", "res-1",
                    "connectionId", socket.connectionId, "epoch", socket.epoch, "result", map("ok", true)));

            HttpResponse<String> response = future.get(5, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(200);
            Map<String, Object> outcome = jsonMap(response);
            assertThat(outcome.get("commandId")).isEqualTo(commandId);
            assertThat(outcome.get("status")).isEqualTo("SUCCEEDED");
            assertThat(map(outcome.get("result"))).containsEntry("ok", true);
            assertThat(outcome.get("duplicate")).isEqualTo(false);
            Map<String, Object> commandView = jsonMap(send("GET",
                    "/api/v1/agents/" + agent.id() + "/commands/" + commandId, null, Map.of()));
            assertThat(commandView.get("status")).isEqualTo("SUCCEEDED");
            assertThat(commandView.get("resultRef")).isEqualTo("res-1");

            Map<String, Object> row = database.jdbc().queryForMap(
                    "SELECT status, result_ref, correlation_id, source_ref, source_agent_id FROM agent_commands WHERE command_id = ?",
                    commandId);
            assertThat(row.get("status")).isEqualTo("SUCCEEDED");
            assertThat(row.get("result_ref")).isEqualTo("res-1");
            assertThat(row.get("correlation_id")).isEqualTo(correlationId);
            assertThat(row.get("source_ref")).isEqualTo("anonymous");
            assertThat(row.get("source_agent_id")).isNull();
            waitUntil(() -> database.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM agent_audit
                    WHERE command_id = ? AND action IN ('COMMAND_ROUTE', 'COMMAND_ACK', 'COMMAND_RESULT')
                    """, Integer.class, commandId) == 3);
            Integer sensitiveColumns = database.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM information_schema.columns
                    WHERE table_schema = 'agent_network' AND table_name = 'agent_commands'
                      AND column_name IN ('args', 'headers', 'payload', 'result')
                    """, Integer.class);
            assertThat(sensitiveColumns).isZero();

            // Same idempotency key returns duplicate and does not route again.
            HttpResponse<String> duplicate = futureFor(agent.id(), commandBody).get(5, TimeUnit.SECONDS);
            assertThat(duplicate.statusCode()).isEqualTo(200);
            Map<String, Object> duplicateOutcome = jsonMap(duplicate);
            assertThat(duplicateOutcome.get("commandId")).isEqualTo(commandId);
            assertThat(duplicateOutcome.get("duplicate")).isEqualTo(true);
            assertThat(socket.pollFrame(300)).isNull();

            // Events are forwarded and queryable by cursor/snapshot.
            String streamId = "stream-" + UUID.randomUUID();
            socket.send(map("v", 1, "type", "event", "eventId", "evt-1", "streamId", streamId,
                    "sequence", 1, "commandId", commandId, "connectionId", socket.connectionId,
                    "epoch", socket.epoch, "payload", map("delta", "a")));
            assertThat(socket.nextFrame().get("type")).isEqualTo("event_ack");
            socket.send(map("v", 1, "type", "event", "eventId", "evt-2", "streamId", streamId,
                    "sequence", 2, "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "payload", map("delta", "b")));
            assertThat(socket.nextFrame().get("type")).isEqualTo("event_ack");

            List<Map<String, Object>> events = listOfMaps(jsonArray(
                    send("GET", "/api/v1/agents/" + agent.id() + "/events?streamId=" + streamId, null, Map.of())));
            assertThat(events).hasSize(2);
            assertThat(events.get(1).get("sequence")).isEqualTo(2);
            List<Map<String, Object>> afterFirst = listOfMaps(jsonArray(
                    send("GET", "/api/v1/agents/" + agent.id() + "/events?streamId=" + streamId + "&sinceSeq=1",
                            null, Map.of())));
            assertThat(afterFirst).hasSize(1);
            assertThat(afterFirst.get(0).get("eventId")).isEqualTo("evt-2");
            Map<String, Object> snapshot = jsonMap(send("GET", "/api/v1/agents/" + agent.id()
                    + "/snapshot?streamId=" + streamId, null, Map.of()));
            assertThat(((Number) snapshot.get("latestEventSeq")).longValue()).isEqualTo(2L);
        }
    }

    @Test
    void reconnectIncrementsEpochAndRejectsStaleFrames() throws Exception {
        Agent agent = createAgent(true);
        AgentSocket first = connect(agent.token());
        Map<String, Object> firstAck = first.hello(agent.id());
        String firstConnectionId = (String) firstAck.get("connectionId");
        long firstEpoch = ((Number) firstAck.get("epoch")).longValue();
        assertThat(firstEpoch).isEqualTo(1L);

        try (AgentSocket second = connect(agent.token())) {
            Map<String, Object> secondAck = second.hello(agent.id());
            assertThat(((Number) secondAck.get("epoch")).longValue()).isEqualTo(2L);
            String secondConnectionId = (String) secondAck.get("connectionId");
            assertThat(secondConnectionId).isNotEqualTo(firstConnectionId);
            assertThat(first.awaitClose()).isEqualTo(4409);

            Map<String, Object> oldRow = database.jdbc().queryForMap(
                    "SELECT state, close_reason FROM agent_connections WHERE connection_id = ?", firstConnectionId);
            assertThat(oldRow.get("state")).isEqualTo("CLOSED");
            assertThat(oldRow.get("close_reason")).isEqualTo("SUPERSEDED");
            assertThat(database.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM agent_connections WHERE agent_id = ? AND state = 'CONNECTED'
                    """, Integer.class, agent.id())).isEqualTo(1);
            assertThat(database.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM agent_audit
                    WHERE agent_id = ? AND action = 'DISCONNECT' AND reason = 'SUPERSEDED'
                      AND metadata->>'connectionId' = ?
                    """, Integer.class, agent.id(), firstConnectionId)).isEqualTo(1);

            second.send(map("v", 1, "type", "ack", "commandId", "cmd-missing",
                    "connectionId", firstConnectionId, "epoch", firstEpoch, "accepted", true));
            Map<String, Object> error = second.nextFrame();
            assertThat(error.get("type")).isEqualTo("error");
            assertThat(error.get("code")).isEqualTo("E_CONFLICT");
            assertThat(database.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM agent_audit
                    WHERE command_id = 'cmd-missing' AND action = 'PROTOCOL_ERROR'
                      AND metadata->>'code' = 'E_CONFLICT'
                    """, Integer.class)).isEqualTo(1);
        } finally {
            first.closeQuietly();
        }
    }

    @Test
    void agentOriginatedCommandBindsSenderAndReturnsResultToSource() throws Exception {
        Agent source = createAgent(true);
        Agent target = createAgent(true);
        try (AgentSocket sourceSocket = connect(source.token());
             AgentSocket targetSocket = connect(target.token())) {
            sourceSocket.hello(source.id());
            targetSocket.hello(target.id());

            sourceSocket.send(map("v", 1, "type", "command.request",
                    "targetAgentId", target.id(), "operation", "op.echo",
                    "args", map("text", "hello"),
                    "headers", map("delegation", "opaque", "sourceAgentId", "forged-agent",
                            "sourceRef", "forged", "fromAgentId", "forged-agent"),
                    "correlationId", "corr-a2a", "idempotencyKey", "idem-a2a",
                    "fromAgentId", "forged-agent", "sourceAgentId", "forged-agent", "sourceRef", "forged",
                    "connectionId", sourceSocket.connectionId, "epoch", sourceSocket.epoch));
            Map<String, Object> accepted = sourceSocket.nextFrame();
            assertThat(accepted.get("type")).isEqualTo("command.accepted");
            assertThat(accepted.get("status")).isEqualTo("ACCEPTED");
            String commandId = (String) accepted.get("commandId");

            Map<String, Object> delivered = targetSocket.nextFrame();
            assertThat(delivered.get("type")).isEqualTo("command");
            assertThat(delivered.get("commandId")).isEqualTo(commandId);
            assertThat(delivered.get("sourceAgentId")).isEqualTo(source.id());
            assertThat(delivered.get("sourceRef")).isEqualTo(source.id());
            assertThat(delivered.get("operation")).isEqualTo("op.echo");
            assertThat(map(delivered.get("headers"))).containsEntry("delegation", "opaque")
                    .containsEntry("sourceAgentId", "forged-agent")
                    .containsEntry("sourceRef", "forged");

            targetSocket.send(map("v", 1, "type", "ack", "commandId", commandId,
                    "connectionId", targetSocket.connectionId, "epoch", targetSocket.epoch, "accepted", true));
            targetSocket.send(map("v", 1, "type", "result", "commandId", commandId, "resultId", "res-a2a",
                    "connectionId", targetSocket.connectionId, "epoch", targetSocket.epoch,
                    "result", map("text", "echo")));

            Map<String, Object> sourceResult = sourceSocket.nextFrame();
            assertThat(sourceResult.get("type")).isEqualTo("command.result");
            assertThat(listOfStrings(sourceResult.get("commandIds"))).contains(commandId);
            assertThat(sourceResult.get("resultId")).isEqualTo("res-a2a");
            assertThat(map(sourceResult.get("result"))).containsEntry("text", "echo");

            Map<String, Object> row = database.jdbc().queryForMap(
                    "SELECT source_agent_id, source_ref, status FROM agent_commands WHERE command_id = ?",
                    commandId);
            assertThat(row.get("source_agent_id")).isEqualTo(source.id());
            assertThat(row.get("source_ref")).isEqualTo(source.id());
            assertThat(row.get("status")).isEqualTo("SUCCEEDED");
            waitUntil(() -> database.jdbc().queryForObject("""
                    SELECT COUNT(*) FROM agent_audit
                    WHERE command_id = ? AND action IN ('COMMAND_ACCEPT', 'COMMAND_ROUTE',
                        'COMMAND_ACK', 'COMMAND_RESULT')
                    """, Integer.class, commandId) == 4);
        }
    }

    @Test
    void aggregateResultOverWssUpdatesAllCommands() throws Exception {
        Agent target = createAgent(true);
        try (AgentSocket socket = connect(target.token())) {
            socket.hello(target.id());
            String correlationId = "corr-agg-" + UUID.randomUUID();
            CompletableFuture<HttpResponse<String>> firstFuture = submitAsync(target.id(), map(
                    "operation", "op.append", "args", map("v", 1), "correlationId", correlationId,
                    "idempotencyKey", "idem-1-" + correlationId));
            CompletableFuture<HttpResponse<String>> secondFuture = submitAsync(target.id(), map(
                    "operation", "op.append", "args", map("v", 2), "correlationId", correlationId,
                    "idempotencyKey", "idem-2-" + correlationId));
            Map<String, Object> firstFrame = socket.nextFrame();
            Map<String, Object> secondFrame = socket.nextFrame();
            String cmd1 = (String) firstFrame.get("commandId");
            String cmd2 = (String) secondFrame.get("commandId");
            assertThat(cmd1).isNotEqualTo(cmd2);

            socket.send(map("v", 1, "type", "ack", "commandId", cmd1,
                    "connectionId", socket.connectionId, "epoch", socket.epoch, "accepted", true));
            socket.send(map("v", 1, "type", "ack", "commandId", cmd2,
                    "connectionId", socket.connectionId, "epoch", socket.epoch, "accepted", true));
            socket.send(map("v", 1, "type", "result", "commandIds", List.of(cmd1, cmd2),
                    "resultId", "res-agg", "correlationId", correlationId,
                    "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "result", map("merged", true)));

            HttpResponse<String> first = firstFuture.get(5, TimeUnit.SECONDS);
            HttpResponse<String> second = secondFuture.get(5, TimeUnit.SECONDS);
            assertThat(first.statusCode()).isEqualTo(200);
            assertThat(second.statusCode()).isEqualTo(200);
            assertThat(jsonMap(first).get("status")).isEqualTo("SUCCEEDED");
            assertThat(jsonMap(second).get("status")).isEqualTo("SUCCEEDED");
            List<Map<String, Object>> rows = database.jdbc().queryForList("""
                    SELECT command_id, status, result_ref, correlation_id FROM agent_commands
                    WHERE command_id IN (?, ?)
                    """, cmd1, cmd2);
            assertThat(rows).hasSize(2);
            assertThat(rows).allSatisfy(row -> {
                assertThat(row.get("status")).isEqualTo("SUCCEEDED");
                assertThat(row.get("result_ref")).isEqualTo("res-agg");
                assertThat(row.get("correlation_id")).isEqualTo(correlationId);
            });
        }
    }

    @Test
    void offlineUnavailableAndCredentialInstanceRevocation() throws Exception {
        Agent offline = createAgent(true);
        HttpResponse<String> offlineResponse = post("/api/v1/agents/" + offline.id() + "/commands",
                map("operation", "op.test"));
        assertThat(offlineResponse.statusCode()).isEqualTo(503);
        assertThat(jsonMap(offlineResponse).toString()).contains("E_UNAVAILABLE");

        Agent revoked = createAgent(true);
        String credentialId;
        try (AgentSocket socket = connect(revoked.token())) {
            socket.hello(revoked.id());
            Map<String, Object> credentialList = database.jdbc().queryForMap(
                    "SELECT credential_id FROM agent_instance_credentials WHERE agent_id = ?", revoked.id());
            credentialId = (String) credentialList.get("credential_id");
            HttpResponse<String> delete = send("DELETE", "/api/v1/admin/instances/" + revoked.id()
                    + "/credentials/" + credentialId, null, adminHeaders());
            assertThat(delete.statusCode()).isEqualTo(204);
            assertThat(socket.awaitClose()).isIn(4401, 1000);
        }
        assertHandshakeRejected(revoked.token());

        // Issuing a new credential after rotation works; revoking the instance is permanent.
        HttpResponse<String> reissue = send("POST", "/api/v1/admin/instances/" + revoked.id() + "/credentials",
                null, adminHeaders());
        assertThat(reissue.statusCode()).isEqualTo(200);
        String newToken = (String) jsonMap(reissue).get("token");
        try (AgentSocket socket = connect(newToken)) {
            socket.hello(revoked.id());
            HttpResponse<String> revokeInstance = send("POST", "/api/v1/admin/instances/" + revoked.id()
                    + "/revoke", null, adminHeaders());
            assertThat(revokeInstance.statusCode()).isEqualTo(200);
            assertThat(jsonMap(revokeInstance).get("revokedAt")).isNotNull();
            assertThat(socket.awaitClose()).isIn(4401, 1000);
        }
        assertHandshakeRejected(newToken);
        HttpResponse<String> issueAfterRevoke = send("POST", "/api/v1/admin/instances/" + revoked.id()
                + "/credentials", null, adminHeaders());
        assertThat(issueAfterRevoke.statusCode()).isEqualTo(404);
    }

    @Test
    void topologyFiltersListedNodesAndRelations() throws Exception {
        Agent a = createAgent(true);
        Agent b = createAgent(true);
        Agent unlisted = createAgent(false);

        HttpResponse<String> createRelation = send("POST", "/api/v1/admin/relations", write(map(
                "relationType", "PARENT_OF", "fromAgentId", a.id(), "toAgentId", b.id(),
                "attributes", map("note", "topology-only"))), adminHeaders());
        assertThat(createRelation.statusCode()).isEqualTo(200);
        String relationId = (String) jsonMap(createRelation).get("relationId");
        HttpResponse<String> unlistedRelation = send("POST", "/api/v1/admin/relations", write(map(
                "relationType", "PEER", "fromAgentId", a.id(), "toAgentId", unlisted.id())), adminHeaders());
        assertThat(unlistedRelation.statusCode()).isEqualTo(200);

        List<Map<String, Object>> listed = listOfMaps(jsonMap(send("GET", "/api/v1/agents?limit=200", null,
                Map.of())).get("items"));
        assertThat(listed).extracting(item -> item.get("agentId")).contains(a.id(), b.id())
                .doesNotContain(unlisted.id());
        Map<String, Object> direct = jsonMap(send("GET", "/api/v1/agents/" + unlisted.id(), null, Map.of()));
        assertThat(direct.get("listed")).isEqualTo(false);
        assertThat(direct.get("agentId")).isEqualTo(unlisted.id());

        Map<String, Object> topology = jsonMap(send("GET", "/api/v1/topology", null, Map.of()));
        List<Map<String, Object>> nodes = listOfMaps(topology.get("nodes"));
        List<Map<String, Object>> edges = listOfMaps(topology.get("edges"));
        assertThat(nodes).extracting(node -> node.get("agentId")).contains(a.id(), b.id())
                .doesNotContain(unlisted.id());
        assertThat(edges).anySatisfy(edge -> {
            assertThat(edge.get("fromAgentId")).isEqualTo(a.id());
            assertThat(edge.get("toAgentId")).isEqualTo(b.id());
            assertThat(edge.get("edgeType")).isEqualTo("PARENT_OF");
        });
        assertThat(edges).noneMatch(edge -> unlisted.id().equals(edge.get("fromAgentId"))
                || unlisted.id().equals(edge.get("toAgentId")));

        List<Map<String, Object>> relations = listOfMaps(jsonArray(
                send("GET", "/api/v1/agents/" + a.id() + "/relations?relationType=PARENT_OF", null, Map.of())));
        assertThat(relations).anySatisfy(relation -> assertThat(relation.get("relationId")).isEqualTo(relationId));

        HttpResponse<String> revokeRelation = send("DELETE", "/api/v1/admin/relations/" + relationId, null,
                adminHeaders());
        assertThat(revokeRelation.statusCode()).isEqualTo(200);
        Map<String, Object> topologyAfter = jsonMap(send("GET", "/api/v1/topology", null, Map.of()));
        assertThat(listOfMaps(topologyAfter.get("edges")))
                .noneMatch(edge -> ("parent:" + relationId).equals(edge.get("edgeId")));
    }

    @Test
    void heartbeatTimeoutClosesConnectionAndDerivesOffline() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("ONLINE");
            waitUntil(() -> "OFFLINE".equals(healthOf(agent.id())));
            waitUntil(() -> "CLOSED".equals((String) latestConnectionRow(agent.id()).get("state")));
            assertThat(socket.awaitClose()).isEqualTo(4408);
            Map<String, Object> row = latestConnectionRow(agent.id());
            assertThat(row.get("state")).isEqualTo("CLOSED");
            assertThat(row.get("close_reason")).isEqualTo("HEARTBEAT_TIMEOUT");
            // Registration identity is retained after heartbeat timeout.
            assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("OFFLINE");
        }
    }

    @Test
    void sseReplaysBufferedEventsAndForwardsLiveEvents() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            String streamId = "sse-" + UUID.randomUUID();
            socket.send(map("v", 1, "type", "event", "eventId", "evt-sse-1", "streamId", streamId,
                    "sequence", 1, "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "payload", map("n", 1)));
            assertThat(socket.nextFrame().get("type")).isEqualTo("event_ack");

            HttpRequest sseRequest = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/agents/"
                            + agent.id() + "/streams/" + streamId + "/events?sinceSeq=0"))
                    .header("Accept", "text/event-stream").GET().build();
            CompletableFuture<HttpResponse<InputStream>> sseFuture =
                    http.sendAsync(sseRequest, HttpResponse.BodyHandlers.ofInputStream());
            Map<String, Object> subscribe = socket.nextFrame();
            assertThat(subscribe.get("type")).isEqualTo("subscribe");
            assertThat(subscribe.get("streamId")).isEqualTo(streamId);
            assertThat(((Number) subscribe.get("sinceSeq")).longValue()).isEqualTo(1L);

            HttpResponse<InputStream> sseResponse = sseFuture.get(5, TimeUnit.SECONDS);
            assertThat(sseResponse.statusCode()).isEqualTo(200);
            BlockingQueue<String> lines = new LinkedBlockingQueue<>();
            Thread reader = new Thread(() -> {
                try (BufferedReader buffered = new BufferedReader(
                        new InputStreamReader(sseResponse.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = buffered.readLine()) != null) {
                        lines.add(line);
                    }
                } catch (Exception ignored) {
                    // stream closed
                }
            });
            reader.setDaemon(true);
            reader.start();
            assertThat(waitForLine(lines, "evt-sse-1")).isTrue();

            try (AgentSocket reconnected = connect(agent.token())) {
                reconnected.hello(agent.id());
                Map<String, Object> resumed = reconnected.nextFrame();
                assertThat(resumed.get("type")).isEqualTo("subscribe");
                assertThat(resumed.get("streamId")).isEqualTo(streamId);
                assertThat(((Number) resumed.get("sinceSeq")).longValue()).isEqualTo(1L);
                assertThat(socket.awaitClose()).isEqualTo(4409);

                reconnected.send(map("v", 1, "type", "event", "eventId", "evt-sse-2", "streamId", streamId,
                        "sequence", 2, "connectionId", reconnected.connectionId, "epoch", reconnected.epoch,
                        "payload", map("n", 2)));
                assertThat(reconnected.nextFrame().get("type")).isEqualTo("event_ack");
                assertThat(waitForLine(lines, "evt-sse-2")).isTrue();

                try (AgentSocket third = connect(agent.token())) {
                    third.hello(agent.id());
                    Map<String, Object> resumedAgain = third.nextFrame();
                    assertThat(resumedAgain.get("type")).isEqualTo("subscribe");
                    assertThat(((Number) resumedAgain.get("sinceSeq")).longValue()).isEqualTo(2L);
                    assertThat(reconnected.awaitClose()).isEqualTo(4409);
                }
            }
            sseResponse.body().close();
        }
    }

    @Test
    void helloWithMismatchedAgentIdAndUnknownCredentialAreRejected() throws Exception {
        Agent first = createAgent(true);
        Agent second = createAgent(true);
        assertHandshakeRejected("unknown-" + UUID.randomUUID());
        try (AgentSocket socket = connect(first.token())) {
            socket.send(map("v", 1, "type", "hello", "agentId", second.id()));
            Map<String, Object> error = socket.nextFrame();
            assertThat(error.get("type")).isEqualTo("error");
            assertThat(error.get("code")).isEqualTo("E_UNAUTHORIZED");
            assertThat(socket.awaitClose()).isEqualTo(4401);
        }
    }

    @Test
    void sseLastEventIdHeaderOverridesStaleSinceSeqQuery() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            String streamId = "sse-" + UUID.randomUUID();
            socket.send(map("v", 1, "type", "event", "eventId", "evt-le-1", "streamId", streamId,
                    "sequence", 1, "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "payload", map("n", 1)));
            assertThat(socket.nextFrame().get("type")).isEqualTo("event_ack");
            socket.send(map("v", 1, "type", "event", "eventId", "evt-le-2", "streamId", streamId,
                    "sequence", 2, "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "payload", map("n", 2)));
            assertThat(socket.nextFrame().get("type")).isEqualTo("event_ack");

            HttpRequest sseRequest = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/agents/"
                            + agent.id() + "/streams/" + streamId + "/events?sinceSeq=0"))
                    .header("Accept", "text/event-stream")
                    .header("Last-Event-ID", "1")
                    .GET().build();
            CompletableFuture<HttpResponse<InputStream>> sseFuture =
                    http.sendAsync(sseRequest, HttpResponse.BodyHandlers.ofInputStream());
            Map<String, Object> subscribe = socket.nextFrame();
            assertThat(subscribe.get("type")).isEqualTo("subscribe");
            assertThat(((Number) subscribe.get("sinceSeq")).longValue()).isEqualTo(2L);

            HttpResponse<InputStream> sseResponse = sseFuture.get(5, TimeUnit.SECONDS);
            assertThat(sseResponse.statusCode()).isEqualTo(200);
            BlockingQueue<String> lines = new LinkedBlockingQueue<>();
            java.util.concurrent.atomic.AtomicBoolean sawOld = new java.util.concurrent.atomic.AtomicBoolean();
            Thread reader = new Thread(() -> {
                try (BufferedReader buffered = new BufferedReader(
                        new InputStreamReader(sseResponse.body(), java.nio.charset.StandardCharsets.UTF_8))) {
                    String line;
                    while ((line = buffered.readLine()) != null) {
                        if (line.contains("evt-le-1")) {
                            sawOld.set(true);
                        }
                        lines.add(line);
                    }
                } catch (Exception ignored) {
                    // stream closed
                }
            });
            reader.setDaemon(true);
            reader.start();
            assertThat(waitForLine(lines, "evt-le-2")).isTrue();
            assertThat(sawOld.get()).isFalse();
            sseResponse.body().close();
        }
    }

    @Test
    void helloDuringGatewayDrainingIsRetryableUnavailable() throws Exception {
        Agent agent = createAgent(true);
        try {
            HttpResponse<String> draining = send("POST", "/api/v1/admin/gateways/" + GATEWAY_ID + "/status",
                    write(map("status", "DRAINING")), adminHeaders());
            assertThat(draining.statusCode()).isEqualTo(200);
            try (AgentSocket socket = connect(agent.token())) {
                Map<String, Object> hello = map("v", 1, "type", "hello", "agentId", agent.id(),
                        "protocolVersion", "v1");
                socket.send(hello);
                Map<String, Object> error = socket.nextFrame();
                assertThat(error.get("type")).isEqualTo("error");
                assertThat(error.get("code")).isEqualTo("E_UNAVAILABLE");
                assertThat(error.get("retryable")).isEqualTo(true);
                assertThat(socket.pollFrame(200)).isNull();

                HttpResponse<String> active = send("POST", "/api/v1/admin/gateways/" + GATEWAY_ID + "/status",
                        write(map("status", "ACTIVE")), adminHeaders());
                assertThat(active.statusCode()).isEqualTo(200);
                socket.send(hello);
                assertThat(socket.nextFrame().get("type")).isEqualTo("hello.ack");
            }
        } finally {
            send("POST", "/api/v1/admin/gateways/" + GATEWAY_ID + "/status",
                    write(map("status", "ACTIVE")), adminHeaders());
        }
    }

    @Test
    void gatewayOfflineClosesSessionsWithRetryableCodeAndAllowsReconnect() throws Exception {
        Agent agent = createAgent(true);
        try {
            try (AgentSocket socket = connect(agent.token())) {
                socket.hello(agent.id());
                int auditBefore = database.jdbc().queryForObject("""
                        SELECT COUNT(*) FROM agent_audit
                        WHERE action = 'GATEWAY_STATUS' AND gateway_id = ?
                        """, Integer.class, GATEWAY_ID);
                HttpResponse<String> offline = send("POST", "/api/v1/admin/gateways/" + GATEWAY_ID + "/status",
                        write(map("status", "OFFLINE")), adminHeaders());
                assertThat(offline.statusCode()).isEqualTo(200);
                assertThat(socket.awaitClose()).isEqualTo(1013);
                assertThat(database.jdbc().queryForObject("""
                        SELECT COUNT(*) FROM agent_audit
                        WHERE action = 'GATEWAY_STATUS' AND gateway_id = ? AND metadata->>'status' = 'OFFLINE'
                        """, Integer.class, GATEWAY_ID)).isGreaterThan(auditBefore);
            }
            HttpResponse<String> active = send("POST", "/api/v1/admin/gateways/" + GATEWAY_ID + "/status",
                    write(map("status", "ACTIVE")), adminHeaders());
            assertThat(active.statusCode()).isEqualTo(200);
            try (AgentSocket reconnected = connect(agent.token())) {
                Map<String, Object> ack = reconnected.hello(agent.id());
                assertThat(((Number) ack.get("epoch")).longValue()).isGreaterThanOrEqualTo(2L);
                assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("ONLINE");
            }
        } finally {
            send("POST", "/api/v1/admin/gateways/" + GATEWAY_ID + "/status",
                    write(map("status", "ACTIVE")), adminHeaders());
        }
    }

    @Test
    void issuingCredentialWithPastExpiresAtIsRejected() throws Exception {
        Agent agent = createAgent(true);
        HttpResponse<String> response = send("POST",
                "/api/v1/admin/instances/" + agent.id() + "/credentials",
                write(map("expiresAt", java.time.Instant.now().minusSeconds(60).toString())), adminHeaders());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat((String) map(jsonMap(response).get("error")).get("code")).isEqualTo("E_VALIDATION");
    }

    @Test
    void rotatingCredentialIssuesNewAndRevokesOldAndClosesSession() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            HttpResponse<String> rotate = send("POST",
                    "/api/v1/admin/instances/" + agent.id() + "/credentials/rotate", null, adminHeaders());
            assertThat(rotate.statusCode()).isEqualTo(200);
            String newToken = (String) jsonMap(rotate).get("token");
            assertThat(newToken).isNotBlank();
            assertThat(socket.awaitClose()).isEqualTo(4401);
            assertHandshakeRejected(agent.token());
            try (AgentSocket fresh = connect(newToken)) {
                fresh.hello(agent.id());
                assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("ONLINE");
            }
        }
    }

    @Test
    void helpQueriesInstanceCatalogAndErrorWithoutCodeFails() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());

            CompletableFuture<HttpResponse<String>> helpFuture = http.sendAsync(
                    HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/agents/" + agent.id() + "/help"))
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
            Map<String, Object> catalogRequest = socket.nextFrame();
            assertThat(catalogRequest.get("type")).isEqualTo("catalog.request");
            socket.send(map("v", 1, "type", "catalog.response",
                    "requestId", catalogRequest.get("requestId"),
                    "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "operations", List.of(map("name", "op.echo", "description", "echo operation",
                            "metadata", map("kind", "test")))));
            HttpResponse<String> help = helpFuture.get(5, TimeUnit.SECONDS);
            assertThat(help.statusCode()).isEqualTo(200);
            // Missing operations is a protocol violation, not an empty catalog.
            CompletableFuture<HttpResponse<String>> missingFuture = http.sendAsync(
                    HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/agents/" + agent.id() + "/help"))
                            .GET().build(), HttpResponse.BodyHandlers.ofString());
            Map<String, Object> secondCatalog = socket.nextFrame();
            assertThat(secondCatalog.get("type")).isEqualTo("catalog.request");
            socket.send(map("v", 1, "type", "catalog.response",
                    "requestId", secondCatalog.get("requestId"),
                    "connectionId", socket.connectionId, "epoch", socket.epoch));
            HttpResponse<String> missing = missingFuture.get(5, TimeUnit.SECONDS);
            assertThat(missing.statusCode()).isEqualTo(400);
            assertThat((String) map(jsonMap(missing).get("error")).get("code")).isEqualTo("E_VALIDATION");
            assertThat(help.body()).contains("op.echo").contains("echo operation");

            CompletableFuture<HttpResponse<String>> commandFuture = submitAsync(agent.id(),
                    map("operation", "op.echo"));
            Map<String, Object> commandFrame = socket.nextFrame();
            String commandId = (String) commandFrame.get("commandId");
            socket.send(map("v", 1, "type", "result", "commandId", commandId,
                    "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "error", map("message", "owner denied")));
            HttpResponse<String> response = commandFuture.get(5, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(200);
            Map<String, Object> outcome = jsonMap(response);
            assertThat(outcome.get("status")).isEqualTo("FAILED");
            assertThat(outcome.get("errorCode")).isEqualTo("E_REJECTED");
            assertThat(outcome.get("errorMessage")).isEqualTo("owner denied");
        }
    }

    @Test
    void revokingUnusedCredentialKeepsSessionUsingOtherCredential() throws Exception {
        Agent agent = createAgent(true);
        HttpResponse<String> second = send("POST", "/api/v1/admin/instances/" + agent.id() + "/credentials",
                null, adminHeaders());
        assertThat(second.statusCode()).isEqualTo(200);
        String secondToken = (String) jsonMap(second).get("token");
        String secondCredentialId = (String) jsonMap(second).get("credentialId");
        String firstCredentialId = database.jdbc().queryForObject("""
                SELECT credential_id FROM agent_instance_credentials
                WHERE agent_id = ? AND credential_id <> ?
                """, String.class, agent.id(), secondCredentialId);

        try (AgentSocket socket = connect(secondToken)) {
            socket.hello(agent.id());
            HttpResponse<String> deleteFirst = send("DELETE", "/api/v1/admin/instances/" + agent.id()
                    + "/credentials/" + firstCredentialId, null, adminHeaders());
            assertThat(deleteFirst.statusCode()).isEqualTo(204);
            Thread.sleep(150);
            assertThat(socket.pollFrame(200)).isNull();
            assertThat(agentDescriptor(agent.id()).get("health")).isEqualTo("ONLINE");
        }
    }

    private static boolean waitForLine(BlockingQueue<String> lines, String token) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            String line = lines.poll(200, TimeUnit.MILLISECONDS);
            if (line != null && line.contains(token)) {
                return true;
            }
        }
        return false;
    }

    @Test
    void agentOriginatedResultIsStoredWhenSourceGoesOffline() throws Exception {
        Agent source = createAgent(true);
        Agent target = createAgent(true);
        AgentSocket sourceSocket = connect(source.token());
        try (AgentSocket targetSocket = connect(target.token())) {
            sourceSocket.hello(source.id());
            targetSocket.hello(target.id());
            sourceSocket.send(map("v", 1, "type", "command.request",
                    "targetAgentId", target.id(), "operation", "op.echo",
                    "connectionId", sourceSocket.connectionId, "epoch", sourceSocket.epoch));
            Map<String, Object> accepted = sourceSocket.nextFrame();
            assertThat(accepted.get("type")).isEqualTo("command.accepted");
            String commandId = (String) accepted.get("commandId");
            Map<String, Object> delivered = targetSocket.nextFrame();
            assertThat(delivered.get("type")).isEqualTo("command");

            sourceSocket.close();
            waitUntil(() -> "OFFLINE".equals(healthOf(source.id())));
            targetSocket.send(map("v", 1, "type", "ack", "commandId", commandId,
                    "connectionId", targetSocket.connectionId, "epoch", targetSocket.epoch, "accepted", true));
            targetSocket.send(map("v", 1, "type", "result", "commandId", commandId,
                    "resultId", "res-offline", "connectionId", targetSocket.connectionId,
                    "epoch", targetSocket.epoch, "result", map("ok", true)));
            waitUntil(() -> "SUCCEEDED".equals((String) commandRow(commandId).get("status")));
            Map<String, Object> command = jsonMap(send("GET",
                    "/api/v1/agents/" + target.id() + "/commands/" + commandId, null, Map.of()));
            assertThat(command.get("status")).isEqualTo("SUCCEEDED");
            assertThat(command.get("sourceAgentId")).isEqualTo(source.id());
            assertThat(command.get("resultRef")).isEqualTo("res-offline");
        } finally {
            sourceSocket.closeQuietly();
        }
    }

    private Map<String, Object> latestConnectionRow(String agentId) {
        return database.jdbc().queryForMap("""
                SELECT state, close_reason FROM agent_connections
                WHERE agent_id = ? ORDER BY epoch DESC LIMIT 1
                """, agentId);
    }

    private Map<String, Object> commandRow(String commandId) {
        return database.jdbc().queryForMap("""
                SELECT status, error_code, result_ref, source_agent_id FROM agent_commands
                WHERE command_id = ?
                """, commandId);
    }

    @Test
    void l0DirectoryFiltersPaginationAndHidesInstructions() throws Exception {
        String type = "l0-" + UUID.randomUUID();
        String otherType = type + "-other";
        Agent alpha = createAgent(true, map("agentType", type, "description", "alpha one-line",
                "instructions", "alpha detailed instructions",
                "capabilitySummary", map("session.create", true, "kind", "alpha")));
        Agent beta = createAgent(true, map("agentType", type, "description", "beta one-line",
                "capabilitySummary", map("kind", "beta")));
        Agent gamma = createAgent(false, map("agentType", type, "description", "gamma one-line",
                "instructions", "gamma detailed instructions"));
        Agent delta = createAgent(true, map("agentType", type, "description", "delta one-line"));
        HttpResponse<String> revoked = send("POST", "/api/v1/admin/instances/" + delta.id() + "/revoke",
                null, adminHeaders());
        assertThat(revoked.statusCode()).isEqualTo(200);
        Agent epsilon = createAgent(true, map("agentType", otherType, "description", "epsilon one-line"));

        try (AgentSocket socket = connect(alpha.token())) {
            socket.hello(alpha.id(), map("agentType", type, "description", "alpha hello one-line",
                    "instructions", "alpha hello detailed",
                    "capabilities", map("session.create", true, "kind", "alpha")));

            HttpResponse<String> pageResp = send("GET", "/api/v1/agents?agentType=" + type, null,
                    callerHeaders("token-a"));
            assertThat(pageResp.statusCode()).isEqualTo(200);
            List<Map<String, Object>> items = listOfMaps(jsonMap(pageResp).get("items"));
            assertThat(items).extracting(item -> item.get("agentId"))
                    .containsExactlyInAnyOrder(alpha.id(), beta.id());
            assertThat(items).noneMatch(item -> gamma.id().equals(item.get("agentId"))
                    || delta.id().equals(item.get("agentId")) || epsilon.id().equals(item.get("agentId")));
            Map<String, Object> alphaItem = items.stream()
                    .filter(item -> alpha.id().equals(item.get("agentId"))).findFirst().orElseThrow();
            assertThat(alphaItem.get("description")).isEqualTo("alpha hello one-line");
            assertThat(alphaItem.get("instructions")).isNull();
            Map<String, Object> betaItem = items.stream()
                    .filter(item -> beta.id().equals(item.get("agentId"))).findFirst().orElseThrow();
            assertThat(betaItem.get("description")).isEqualTo("beta one-line");
            assertThat(betaItem.get("instructions")).isNull();

            List<Map<String, Object>> byKey = listOfMaps(jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&capability=kind", null, callerHeaders("token-a")))
                    .get("items"));
            assertThat(byKey).extracting(item -> item.get("agentId"))
                    .containsExactlyInAnyOrder(alpha.id(), beta.id());
            List<Map<String, Object>> byAlphaKey = listOfMaps(jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&capability=session.create", null,
                    callerHeaders("token-a"))).get("items"));
            assertThat(byAlphaKey).extracting(item -> item.get("agentId")).containsExactly(alpha.id());
            List<Map<String, Object>> byScalar = listOfMaps(jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&capability=beta", null, callerHeaders("token-a")))
                    .get("items"));
            assertThat(byScalar).extracting(item -> item.get("agentId")).containsExactly(beta.id());

            for (String health : List.of("ONLINE", "online")) {
                List<Map<String, Object>> online = listOfMaps(jsonMap(send("GET",
                        "/api/v1/agents?agentType=" + type + "&health=" + health, null,
                        callerHeaders("token-a"))).get("items"));
                assertThat(online).extracting(item -> item.get("agentId")).containsExactly(alpha.id());
            }
            HttpResponse<String> unknownHealthResponse = send("GET",
                    "/api/v1/agents?agentType=" + type + "&health=UNKNOWN", null, callerHeaders("token-a"));
            assertThat(unknownHealthResponse.statusCode()).isEqualTo(200);
            assertThat(listOfMaps(jsonMap(unknownHealthResponse).get("items"))).isEmpty();

            String sortedFirst = alpha.id().compareTo(beta.id()) < 0 ? alpha.id() : beta.id();
            String sortedSecond = sortedFirst.equals(alpha.id()) ? beta.id() : alpha.id();
            Map<String, Object> firstPage = jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&limit=1", null, callerHeaders("token-a")));
            List<Map<String, Object>> firstItems = listOfMaps(firstPage.get("items"));
            assertThat(firstItems).hasSize(1);
            assertThat(firstItems.get(0).get("agentId")).isEqualTo(sortedFirst);
            assertThat(firstPage.get("nextCursor")).isEqualTo(sortedFirst);
            Map<String, Object> secondPage = jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&limit=1&cursor=" + sortedFirst, null,
                    callerHeaders("token-a")));
            assertThat(listOfMaps(secondPage.get("items")))
                    .extracting(item -> item.get("agentId")).containsExactly(sortedSecond);
            assertThat(secondPage.get("nextCursor")).isNull();

            assertThat(listOfMaps(jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&limit=0", null, callerHeaders("token-a")))
                    .get("items"))).hasSize(1);
            assertThat(listOfMaps(jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type + "&limit=500", null, callerHeaders("token-a")))
                    .get("items"))).hasSize(2);
            HttpResponse<String> badLimit = send("GET",
                    "/api/v1/agents?agentType=" + type + "&limit=abc", null, callerHeaders("token-a"));
            assertThat(badLimit.statusCode()).isEqualTo(400);
            assertThat((String) map(jsonMap(badLimit).get("error")).get("code")).isEqualTo("E_VALIDATION");

            HttpResponse<String> invalidCaller = send("GET", "/api/v1/agents", null,
                    Map.of("Authorization", "Bearer invalid-token"));
            assertThat(invalidCaller.statusCode()).isEqualTo(401);

            String bulkType = "bulk-" + UUID.randomUUID();
            try {
                List<Object[]> bulkRows = new ArrayList<>();
                for (int i = 0; i < 201; i++) {
                    bulkRows.add(new Object[]{"bulk-agent-" + bulkType + "-" + String.format("%03d", i), bulkType,
                            "Bulk " + i});
                }
                database.jdbc().batchUpdate("""
                        INSERT INTO agent_instances (agent_id, agent_type, display_name, protocol_version,
                            catalog_version, listed, registered_at, updated_at)
                        VALUES (?, ?, ?, 'v1', 'v1', true, now(), now())
                        """, bulkRows);
                Map<String, Object> clamped = jsonMap(send("GET",
                        "/api/v1/agents?agentType=" + bulkType + "&limit=500", null, callerHeaders("token-a")));
                assertThat(listOfMaps(clamped.get("items"))).hasSize(200);
                assertThat(clamped.get("nextCursor")).isNotNull();
                HttpResponse<String> hugeLimit = send("GET",
                        "/api/v1/agents?agentType=" + bulkType + "&limit=9999999999", null,
                        callerHeaders("token-a"));
                assertThat(hugeLimit.statusCode()).isEqualTo(200);
                Map<String, Object> hugeLimitPage = jsonMap(hugeLimit);
                assertThat(listOfMaps(hugeLimitPage.get("items"))).hasSize(200);
                assertThat(hugeLimitPage.get("nextCursor")).isNotNull();
            } finally {
                database.jdbc().update("DELETE FROM agent_instances WHERE agent_type = ?", bulkType);
            }

            Map<String, Object> gammaDirect = jsonMap(send("GET", "/api/v1/agents/" + gamma.id(), null,
                    callerHeaders("token-a")));
            assertThat(gammaDirect.get("listed")).isEqualTo(false);
            assertThat(gammaDirect.get("description")).isEqualTo("gamma one-line");
            assertThat(gammaDirect.get("instructions")).isEqualTo("gamma detailed instructions");
            Map<String, Object> alphaDirect = jsonMap(send("GET", "/api/v1/agents/" + alpha.id(), null,
                    callerHeaders("token-a")));
            assertThat(alphaDirect.get("description")).isEqualTo("alpha hello one-line");
            assertThat(alphaDirect.get("instructions")).isEqualTo("alpha hello detailed");
            Map<String, Object> deltaDirect = jsonMap(send("GET", "/api/v1/agents/" + delta.id(), null,
                    callerHeaders("token-a")));
            assertThat(deltaDirect.get("revokedAt")).isNotNull();
            assertThat(deltaDirect.get("health")).isEqualTo("OFFLINE");
            assertThat(deltaDirect.get("listed")).isEqualTo(true);

            HttpResponse<String> unknown = send("GET", "/api/v1/agents/not-registered-" + UUID.randomUUID(),
                    null, callerHeaders("token-a"));
            assertThat(unknown.statusCode()).isEqualTo(404);

            HttpResponse<String> relation = send("POST", "/api/v1/admin/relations", write(map(
                    "relationType", "PARENT_OF", "fromAgentId", alpha.id(), "toAgentId", beta.id())),
                    adminHeaders());
            assertThat(relation.statusCode()).isEqualTo(200);
            List<String> relationIds = new ArrayList<>();
            relationIds.add((String) jsonMap(relation).get("relationId"));
            for (Map<String, Object> extra : List.of(
                    map("relationType", "PEER", "fromAgentId", alpha.id(), "toAgentId", gamma.id()),
                    map("relationType", "PEER", "fromAgentId", alpha.id(), "toAgentId", epsilon.id()))) {
                HttpResponse<String> created = send("POST", "/api/v1/admin/relations", write(extra),
                        adminHeaders());
                assertThat(created.statusCode()).isEqualTo(200);
                relationIds.add((String) jsonMap(created).get("relationId"));
            }
            Map<String, Object> topology = jsonMap(send("GET", "/api/v1/topology?agentType=" + type,
                    null, callerHeaders("token-a")));
            List<Map<String, Object>> nodes = listOfMaps(topology.get("nodes"));
            assertThat(nodes).extracting(node -> node.get("agentId"))
                    .containsExactlyInAnyOrder(alpha.id(), beta.id());
            List<Map<String, Object>> edges = listOfMaps(topology.get("edges"));
            assertThat(edges).hasSize(1);
            assertThat(edges.get(0).get("fromAgentId")).isEqualTo(alpha.id());
            assertThat(edges.get(0).get("toAgentId")).isEqualTo(beta.id());
            Map<String, Object> onlineTopology = jsonMap(send("GET",
                    "/api/v1/topology?agentType=" + type + "&health=ONLINE", null,
                    callerHeaders("token-a")));
            assertThat(listOfMaps(onlineTopology.get("nodes")))
                    .extracting(node -> node.get("agentId")).containsExactly(alpha.id());
            assertThat(listOfMaps(onlineTopology.get("edges"))).isEmpty();
            Map<String, Object> filteredTopology = jsonMap(send("GET",
                    "/api/v1/topology?agentType=" + type + "&agentId=" + beta.id(), null,
                    callerHeaders("token-a")));
            assertThat(listOfMaps(filteredTopology.get("nodes")))
                    .extracting(node -> node.get("agentId")).containsExactly(beta.id());
            assertThat(listOfMaps(filteredTopology.get("edges"))).isEmpty();
            for (String relationId : relationIds) {
                send("DELETE", "/api/v1/admin/relations/" + relationId, null, adminHeaders());
            }
        }
    }

    @Test
    void agentProfileDescriptionInstructionsAndValidation() throws Exception {
        String type = "t3-" + UUID.randomUUID();
        Agent agent = createAgent(false, map("agentType", type, "description", "initial one-line",
                "instructions", "initial detailed"));
        Map<String, Object> registered = agentDescriptor(agent.id());
        assertThat(registered.get("description")).isEqualTo("initial one-line");
        assertThat(registered.get("instructions")).isEqualTo("initial detailed");
        assertThat(registered.get("listed")).isEqualTo(false);
        assertThat(registered.get("health")).isEqualTo("OFFLINE");

        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id(), map("agentType", type, "description", "hello one-line",
                    "instructions", "hello detailed", "listed", true,
                    "capabilities", map("ops", List.of("op.updated"), "kind", "profile"),
                    "metadata", map("owner", "updated-value")));
            Map<String, Object> online = agentDescriptor(agent.id());
            assertThat(online.get("health")).isEqualTo("ONLINE");
            assertThat(online.get("description")).isEqualTo("hello one-line");
            assertThat(online.get("instructions")).isEqualTo("hello detailed");
            assertThat(online.get("listed")).isEqualTo(false);
            assertThat(online).doesNotContainKeys("owner", "dataScope", "visibility");
            assertThat(map(online.get("capabilitySummary"))).containsEntry("kind", "profile")
                    .containsEntry("ops", List.of("op.updated"));
            assertThat(map(online.get("metadata"))).containsEntry("owner", "updated-value");
            assertThat(listOfMaps(jsonMap(send("GET",
                    "/api/v1/agents?agentType=" + type, null, callerHeaders("token-a"))).get("items")))
                    .as("hello cannot make an unlisted agent visible").isEmpty();
        }
        waitUntil(() -> "OFFLINE".equals(healthOf(agent.id())));

        HttpResponse<String> listed = send("POST", "/api/v1/admin/instances/" + agent.id() + "/listed",
                write(map("listed", true)), adminHeaders());
        assertThat(listed.statusCode()).isEqualTo(200);
        assertThat(jsonMap(listed).get("listed")).isEqualTo(true);
        Map<String, Object> l0AfterListed = listOfMaps(jsonMap(send("GET",
                "/api/v1/agents?agentType=" + type, null, callerHeaders("token-a"))).get("items"))
                .stream().filter(item -> agent.id().equals(item.get("agentId"))).findFirst().orElseThrow();
        assertThat(l0AfterListed.get("description")).isEqualTo("hello one-line");
        assertThat(l0AfterListed.get("instructions")).isNull();

        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id(), map("agentType", type, "listed", false));
            Map<String, Object> preserved = agentDescriptor(agent.id());
            assertThat(preserved.get("description")).isEqualTo("hello one-line");
            assertThat(preserved.get("instructions")).isEqualTo("hello detailed");
            assertThat(preserved.get("listed")).isEqualTo(true);
        }

        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id(), map("agentType", type, "description", "   ", "instructions", "\t\n "));
            Map<String, Object> blankPreserved = agentDescriptor(agent.id());
            assertThat(blankPreserved.get("description")).isEqualTo("hello one-line");
            assertThat(blankPreserved.get("instructions")).isEqualTo("hello detailed");
        }

        String badAgentId = "it-" + UUID.randomUUID();
        HttpResponse<String> badDescription = send("POST", "/api/v1/admin/instances",
                write(map("agentId", badAgentId, "listed", false,
                        "description", "x".repeat(1025))), adminHeaders());
        assertThat(badDescription.statusCode()).isEqualTo(400);
        assertThat((String) map(jsonMap(badDescription).get("error")).get("code")).isEqualTo("E_VALIDATION");
        HttpResponse<String> badInstructions = send("POST", "/api/v1/admin/instances",
                write(map("agentId", badAgentId, "listed", false,
                        "instructions", "x".repeat(32 * 1024 + 1))), adminHeaders());
        assertThat(badInstructions.statusCode()).isEqualTo(400);
        assertThat((String) map(jsonMap(badInstructions).get("error")).get("code")).isEqualTo("E_VALIDATION");
        HttpResponse<String> emojiDescription = send("POST", "/api/v1/admin/instances",
                write(map("agentId", "emoji-" + UUID.randomUUID(), "listed", false,
                        "description", "😀".repeat(1024))), adminHeaders());
        assertThat(emojiDescription.statusCode()).isEqualTo(200);
        assertThat(jsonMap(emojiDescription).get("description")).isEqualTo("😀".repeat(1024));
        HttpResponse<String> blankDescription = send("POST", "/api/v1/admin/instances",
                write(map("agentId", "blank-" + UUID.randomUUID(), "listed", false,
                        "description", " ".repeat(1025), "instructions", " \t ")), adminHeaders());
        assertThat(blankDescription.statusCode()).isEqualTo(200);
        assertThat(jsonMap(blankDescription).get("description")).isNull();
        assertThat(jsonMap(blankDescription).get("instructions")).isNull();

        Agent overlongHello = createAgent(false, map("description", "keep-description"));
        try (AgentSocket socket = connect(overlongHello.token())) {
            socket.send(map("v", 1, "type", "hello", "agentId", overlongHello.id(),
                    "description", "x".repeat(1025)));
            Map<String, Object> error = socket.nextFrame();
            assertThat(error.get("type")).isEqualTo("error");
            assertThat(error.get("code")).isEqualTo("E_VALIDATION");
            socket.send(map("v", 1, "type", "hello", "agentId", overlongHello.id(),
                    "instructions", "x".repeat(32 * 1024 + 1)));
            Map<String, Object> instructionsError = socket.nextFrame();
            assertThat(instructionsError.get("type")).isEqualTo("error");
            assertThat(instructionsError.get("code")).isEqualTo("E_VALIDATION");
        }
        assertThat(healthOf(overlongHello.id())).isEqualTo("OFFLINE");
        Map<String, Object> unchanged = agentDescriptor(overlongHello.id());
        assertThat(unchanged.get("description")).isEqualTo("keep-description");
        assertThat(unchanged.get("instructions")).isNull();
    }

    @Test
    void helpForwardsSourceRefAndRespectsTargetFiltering() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());

            CompletableFuture<HttpResponse<String>> futureA = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> requestA = awaitCatalogRequest(socket);
            assertThat(requestA.get("sourceRef")).isEqualTo("caller-a");
            assertThat(requestA).doesNotContainKey("headers");
            assertThat(String.valueOf(requestA)).doesNotContain("token-a");
            sendCatalogResponse(socket, requestA, map("operations",
                    List.of(map("name", "op.a"), map("name", "op.common"))));
            HttpResponse<String> responseA = futureA.get(5, TimeUnit.SECONDS);
            assertThat(responseA.statusCode()).isEqualTo(200);
            assertThat(listOfMaps(jsonArray(responseA))).extracting(item -> item.get("name"))
                    .containsExactly("op.a", "op.common");

            CompletableFuture<HttpResponse<String>> futureB = helpRequest(agent.id(), null, "token-b");
            Map<String, Object> requestB = awaitCatalogRequest(socket);
            assertThat(requestB.get("sourceRef")).isEqualTo("caller-b");
            sendCatalogResponse(socket, requestB, map("operations",
                    List.of(map("name", "op.b"), map("name", "op.common"))));
            HttpResponse<String> responseB = futureB.get(5, TimeUnit.SECONDS);
            assertThat(listOfMaps(jsonArray(responseB))).extracting(item -> item.get("name"))
                    .containsExactly("op.b", "op.common");

            CompletableFuture<HttpResponse<String>> spoofedFuture = helpRequest(agent.id(), null, "token-a",
                    Map.of("X-Source-Ref", "caller-b"));
            Map<String, Object> spoofedRequest = awaitCatalogRequest(socket);
            assertThat(spoofedRequest.get("sourceRef")).isEqualTo("caller-a");
            sendCatalogResponse(socket, spoofedRequest, map("operations",
                    List.of(map("name", "op.a"))));
            HttpResponse<String> spoofed = spoofedFuture.get(5, TimeUnit.SECONDS);
            assertThat(spoofed.statusCode()).isEqualTo(200);
            assertThat(listOfMaps(jsonArray(spoofed))).extracting(item -> item.get("name"))
                    .containsExactly("op.a");

            CompletableFuture<HttpResponse<String>> hiddenFuture = helpRequest(agent.id(),
                    "operation=op.b", "token-a");
            Map<String, Object> hiddenRequest = awaitCatalogRequest(socket);
            assertThat(hiddenRequest.get("sourceRef")).isEqualTo("caller-a");
            sendCatalogResponse(socket, hiddenRequest, map("operations",
                    List.of(map("name", "op.a"), map("name", "op.common"))));
            HttpResponse<String> hidden = hiddenFuture.get(5, TimeUnit.SECONDS);
            assertThat(hidden.statusCode()).isEqualTo(404);
            assertThat((String) map(jsonMap(hidden).get("error")).get("code")).isEqualTo("E_NOT_FOUND");

            CompletableFuture<HttpResponse<String>> anonymousFuture = helpRequest(agent.id(), null, null);
            Map<String, Object> anonymousRequest = awaitCatalogRequest(socket);
            assertThat(anonymousRequest.get("sourceRef")).isEqualTo("anonymous");
            sendCatalogResponse(socket, anonymousRequest, map("operations",
                    List.of(map("name", "op.anon"))));
            HttpResponse<String> anonymous = anonymousFuture.get(5, TimeUnit.SECONDS);
            assertThat(anonymous.statusCode()).isEqualTo(200);
            assertThat(listOfMaps(jsonArray(anonymous))).extracting(item -> item.get("name"))
                    .containsExactly("op.anon");
        }
    }

    @Test
    void helpProjectsSummaryAndValidatesOperationDescriptors() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            Map<String, Object> full = map(
                    "name", "session.create", "version", "v2", "description", "Create a session",
                    "inputSchema", map("type", "object", "properties", map("title", map("type", "string"))),
                    "outputSchema", map("type", "object"), "sideEffect", "WRITE",
                    "requiredActions", List.of("session.create"), "idempotent", true,
                    "timeoutMs", 15000, "errors", List.of("E_REJECTED"),
                    "examples", List.of("{\"title\":\"Demo\"}"), "metadata", map("group", "sessions"));
            Map<String, Object> minimal = map("name", "ping");

            CompletableFuture<HttpResponse<String>> listFuture = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> request = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, request, map("operations", List.of(full, minimal)));
            HttpResponse<String> listResponse = listFuture.get(5, TimeUnit.SECONDS);
            assertThat(listResponse.statusCode()).isEqualTo(200);
            List<Map<String, Object>> summaries = listOfMaps(jsonArray(listResponse));
            assertThat(summaries).hasSize(2);
            Map<String, Object> fullSummary = summaries.stream()
                    .filter(item -> "session.create".equals(item.get("name"))).findFirst().orElseThrow();
            assertThat(fullSummary).containsKeys("name", "version", "description", "sideEffect",
                    "requiredActions", "idempotent", "metadata");
            assertThat(fullSummary).doesNotContainKeys("inputSchema", "outputSchema", "timeoutMs",
                    "errors", "examples");
            assertThat(fullSummary.get("version")).isEqualTo("v2");
            assertThat(fullSummary.get("sideEffect")).isEqualTo("WRITE");
            assertThat(fullSummary.get("idempotent")).isEqualTo(true);
            assertThat(listOfStrings(fullSummary.get("requiredActions"))).containsExactly("session.create");
            Map<String, Object> minimalSummary = summaries.stream()
                    .filter(item -> "ping".equals(item.get("name"))).findFirst().orElseThrow();
            assertThat(minimalSummary.get("version")).isEqualTo("v1");
            assertThat(minimalSummary.get("description")).isEqualTo("");
            assertThat(minimalSummary.get("sideEffect")).isNull();
            assertThat(listOfStrings(minimalSummary.get("requiredActions"))).isEmpty();
            assertThat(minimalSummary.get("idempotent")).isEqualTo(false);
            assertThat(map(minimalSummary.get("metadata"))).isEmpty();

            CompletableFuture<HttpResponse<String>> detailFuture = helpRequest(agent.id(),
                    "operation=session.create", "token-a");
            Map<String, Object> detailRequest = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, detailRequest, map("operations", List.of(full, minimal)));
            HttpResponse<String> detailResponse = detailFuture.get(5, TimeUnit.SECONDS);
            assertThat(detailResponse.statusCode()).isEqualTo(200);
            Map<String, Object> detail = jsonMap(detailResponse);
            assertThat(detail).containsKeys("name", "version", "description", "inputSchema", "outputSchema",
                    "sideEffect", "requiredActions", "idempotent", "timeoutMs", "errors", "examples", "metadata");
            assertThat(map(detail.get("inputSchema"))).containsEntry("type", "object");
            assertThat(((Number) detail.get("timeoutMs")).longValue()).isEqualTo(15000L);
            assertThat(listOfStrings(detail.get("errors"))).containsExactly("E_REJECTED");
            assertThat(listOfStrings(detail.get("examples"))).containsExactly("{\"title\":\"Demo\"}");

            CompletableFuture<HttpResponse<String>> minimalDetailFuture = helpRequest(agent.id(),
                    "operation=ping", "token-a");
            Map<String, Object> minimalDetailRequest = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, minimalDetailRequest, map("operations", List.of(full, minimal)));
            HttpResponse<String> minimalDetailResponse = minimalDetailFuture.get(5, TimeUnit.SECONDS);
            assertThat(minimalDetailResponse.statusCode()).isEqualTo(200);
            Map<String, Object> minimalDetail = jsonMap(minimalDetailResponse);
            assertThat(minimalDetail).containsKeys("sideEffect", "timeoutMs");
            assertThat(minimalDetail.get("sideEffect")).isNull();
            assertThat(minimalDetail.get("timeoutMs")).isNull();
            assertThat(minimalDetail.get("version")).isEqualTo("v1");
            assertThat(minimalDetail.get("description")).isEqualTo("");
            assertThat(map(minimalDetail.get("inputSchema"))).isEmpty();

            CompletableFuture<HttpResponse<String>> missingFuture = helpRequest(agent.id(),
                    "operation=missing", "token-a");
            Map<String, Object> missingRequest = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, missingRequest, map("operations", List.of(full)));
            HttpResponse<String> missing = missingFuture.get(5, TimeUnit.SECONDS);
            assertThat(missing.statusCode()).isEqualTo(404);
            assertThat((String) map(jsonMap(missing).get("error")).get("code")).isEqualTo("E_NOT_FOUND");

            assertCatalogValidationError(socket, agent.id(), Map.of());
            assertCatalogValidationError(socket, agent.id(), map("operations", "not-an-array"));
            assertCatalogValidationError(socket, agent.id(), map("operations", List.of("not-an-object")));
            assertCatalogValidationError(socket, agent.id(), map("operations", List.of(map("description", "no name"))));
            assertCatalogValidationError(socket, agent.id(), map("operations", List.of(map("name", " "))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "dup"), map("name", "dup"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "description", 5))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "inputSchema", List.of()))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "outputSchema", "not-object"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "requiredActions", "not-array"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "requiredActions", List.of(" ")))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "requiredActions", List.of(1)))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "idempotent", "true"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "timeoutMs", 0))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "timeoutMs", -1))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "timeoutMs", 1.5))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "timeoutMs", "100"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "errors", "not-array"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "errors", List.of(1)))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "examples", List.of(1)))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "metadata", "not-object"))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "version", ""))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", 123))));
            assertCatalogValidationError(socket, agent.id(), map("operations",
                    List.of(map("name", "op", "sideEffect", "OTHER"))));
            assertCatalogValidationError(socket, agent.id(), map("error", "catalog unavailable"));
            assertCatalogValidationError(socket, agent.id(), map("error", map("message", 123)));
            assertCatalogValidationError(socket, agent.id(), map("error", map("code", 5)));

            CompletableFuture<HttpResponse<String>> errorFuture = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> errorRequest = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, errorRequest, map("error", map("message", "catalog unavailable")));
            HttpResponse<String> errorResponse = errorFuture.get(5, TimeUnit.SECONDS);
            assertThat(errorResponse.statusCode()).isEqualTo(422);
            Map<String, Object> errorBody = map(jsonMap(errorResponse).get("error"));
            assertThat(errorBody.get("code")).isEqualTo("E_UNSUPPORTED");
            assertThat(errorBody.get("message")).isEqualTo("catalog unavailable");

            CompletableFuture<HttpResponse<String>> emptyErrorFuture = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> emptyErrorRequest = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, emptyErrorRequest, map("error", map()));
            HttpResponse<String> emptyErrorResponse = emptyErrorFuture.get(5, TimeUnit.SECONDS);
            assertThat(emptyErrorResponse.statusCode()).isEqualTo(422);
            Map<String, Object> emptyErrorBody = map(jsonMap(emptyErrorResponse).get("error"));
            assertThat(emptyErrorBody.get("code")).isEqualTo("E_UNSUPPORTED");
            assertThat(emptyErrorBody.get("message")).isEqualTo("operation catalog unavailable");
        }
    }

    @Test
    void helpFailureTimeoutAndStaleBinding() throws Exception {
        Agent offline = createAgent(true);
        HttpResponse<String> offlineResponse = helpRequest(offline.id(), null, "token-a").get(5, TimeUnit.SECONDS);
        assertThat(offlineResponse.statusCode()).isEqualTo(503);
        Map<String, Object> offlineError = map(jsonMap(offlineResponse).get("error"));
        assertThat(offlineError.get("code")).isEqualTo("E_UNAVAILABLE");
        assertThat(offlineError.get("retryable")).isEqualTo(true);

        Agent revoked = createAgent(true);
        send("POST", "/api/v1/admin/instances/" + revoked.id() + "/revoke", null, adminHeaders());
        HttpResponse<String> revokedResponse = helpRequest(revoked.id(), null, "token-a").get(5, TimeUnit.SECONDS);
        assertThat(revokedResponse.statusCode()).isEqualTo(404);
        assertThat((String) map(jsonMap(revokedResponse).get("error")).get("code")).isEqualTo("E_NOT_FOUND");

        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            CompletableFuture<HttpResponse<String>> staleFuture = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> staleRequest = awaitCatalogRequest(socket);
            socket.send(map("v", 1, "type", "catalog.response", "requestId", "wrong-request-id",
                    "connectionId", socket.connectionId, "epoch", socket.epoch,
                    "operations", List.of(map("name", "op.echo"))));
            Map<String, Object> staleError = socket.nextFrame();
            assertThat(staleError.get("type")).isEqualTo("error");
            assertThat(staleError.get("code")).isEqualTo("E_CONFLICT");
            sendCatalogResponse(socket, staleRequest, map("operations", List.of(map("name", "op.echo"))));
            HttpResponse<String> staleResponse = staleFuture.get(5, TimeUnit.SECONDS);
            assertThat(staleResponse.statusCode()).isEqualTo(200);

            CompletableFuture<HttpResponse<String>> timeoutFuture = helpRequest(agent.id(), null, "token-a");
            awaitCatalogRequest(socket);
            HttpResponse<String> timeoutResponse = timeoutFuture.get(8, TimeUnit.SECONDS);
            assertThat(timeoutResponse.statusCode()).isEqualTo(504);
            Map<String, Object> timeoutError = map(jsonMap(timeoutResponse).get("error"));
            assertThat(timeoutError.get("code")).isEqualTo("E_UNKNOWN");
            assertThat(timeoutError.get("retryable")).isEqualTo(true);
        }
    }

    @Test
    void helpReconnectAndEpochFencing() throws Exception {
        Agent agent = createAgent(true);
        HttpResponse<String> offline = helpRequest(agent.id(), null, "token-a").get(5, TimeUnit.SECONDS);
        assertThat(offline.statusCode()).isEqualTo(503);
        assertThat((String) map(jsonMap(offline).get("error")).get("code")).isEqualTo("E_UNAVAILABLE");

        try (AgentSocket first = connect(agent.token())) {
            first.hello(agent.id());
            CompletableFuture<HttpResponse<String>> oldFuture = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> oldRequest = awaitCatalogRequest(first);
            try (AgentSocket second = connect(agent.token())) {
                second.hello(agent.id());
                assertThat(second.epoch).isGreaterThan(first.epoch);
                assertThat(first.awaitClose()).isEqualTo(4409);

                second.send(map("v", 1, "type", "catalog.response",
                        "requestId", oldRequest.get("requestId"),
                        "connectionId", first.connectionId, "epoch", first.epoch,
                        "operations", List.of(map("name", "op.stale"))));
                Map<String, Object> staleError = second.nextFrame();
                assertThat(staleError.get("type")).isEqualTo("error");
                assertThat(staleError.get("code")).isEqualTo("E_CONFLICT");

                second.send(map("v", 1, "type", "catalog.response",
                        "requestId", oldRequest.get("requestId"),
                        "connectionId", second.connectionId, "epoch", second.epoch,
                        "operations", List.of(map("name", "op.new"))));
                Map<String, Object> epochError = second.nextFrame();
                assertThat(epochError.get("type")).isEqualTo("error");
                assertThat(epochError.get("code")).isEqualTo("E_CONFLICT");

                CompletableFuture<HttpResponse<String>> newFuture = helpRequest(agent.id(), null, "token-a");
                Map<String, Object> newRequest = awaitCatalogRequest(second);
                sendCatalogResponse(second, newRequest,
                        map("operations", List.of(map("name", "op.new"))));
                HttpResponse<String> newResponse = newFuture.get(5, TimeUnit.SECONDS);
                assertThat(newResponse.statusCode()).isEqualTo(200);
                assertThat(listOfMaps(jsonArray(newResponse))).extracting(item -> item.get("name"))
                        .containsExactly("op.new");

                HttpResponse<String> oldResponse = oldFuture.get(8, TimeUnit.SECONDS);
                assertThat(oldResponse.statusCode()).isEqualTo(504);
                Map<String, Object> oldError = map(jsonMap(oldResponse).get("error"));
                assertThat(oldError.get("code")).isEqualTo("E_UNKNOWN");
                assertThat(oldError.get("retryable")).isEqualTo(true);
            }
        }
    }

    @Test
    void helpDisconnectWhilePendingTimesOut() throws Exception {
        Agent agent = createAgent(true);
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id());
            CompletableFuture<HttpResponse<String>> future = helpRequest(agent.id(), null, "token-a");
            awaitCatalogRequest(socket);
            socket.closeQuietly();
            HttpResponse<String> response = future.get(8, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(504);
            Map<String, Object> error = map(jsonMap(response).get("error"));
            assertThat(error.get("code")).isEqualTo("E_UNKNOWN");
            assertThat(error.get("retryable")).isEqualTo(true);
        }
    }

    @Test
    void v42MinimalHelloAndCatalogRemainCompatible() throws Exception {
        String type = "t7-" + UUID.randomUUID();
        Agent agent = createAgent(true, map("agentType", type));
        Map<String, Object> before = agentDescriptor(agent.id());
        assertThat(before.get("description")).isNull();
        assertThat(before.get("instructions")).isNull();
        try (AgentSocket socket = connect(agent.token())) {
            socket.hello(agent.id(), map("agentType", type));
            Map<String, Object> online = agentDescriptor(agent.id());
            assertThat(online.get("health")).isEqualTo("ONLINE");
            assertThat(online.get("description")).isNull();
            assertThat(online.get("instructions")).isNull();
            HttpResponse<String> l0Response = send("GET", "/api/v1/agents?agentType=" + type, null,
                    callerHeaders("token-a"));
            assertThat(l0Response.statusCode()).isEqualTo(200);
            Map<String, Object> l0Item = listOfMaps(jsonMap(l0Response).get("items")).get(0);
            assertThat(l0Item.get("agentId")).isEqualTo(agent.id());
            assertThat(l0Item.get("description")).isNull();
            assertThat(l0Item.get("instructions")).isNull();

            CompletableFuture<HttpResponse<String>> listFuture = helpRequest(agent.id(), null, "token-a");
            Map<String, Object> request = awaitCatalogRequest(socket);
            assertThat(request.get("sourceRef")).isEqualTo("caller-a");
            sendCatalogResponse(socket, request, map("operations",
                    List.of(map("name", "op.echo", "description", "echo operation",
                            "metadata", map("kind", "legacy")))));
            HttpResponse<String> listResponse = listFuture.get(5, TimeUnit.SECONDS);
            assertThat(listResponse.statusCode()).isEqualTo(200);
            Map<String, Object> summary = listOfMaps(jsonArray(listResponse)).get(0);
            assertThat(summary.get("name")).isEqualTo("op.echo");
            assertThat(summary.get("version")).isEqualTo("v1");
            assertThat(summary.get("description")).isEqualTo("echo operation");
            assertThat(map(summary.get("metadata"))).containsEntry("kind", "legacy");
            assertThat(summary).doesNotContainKeys("inputSchema", "outputSchema", "errors", "examples");

            CompletableFuture<HttpResponse<String>> detailFuture = helpRequest(agent.id(),
                    "operation=op.echo", "token-a");
            Map<String, Object> detailRequest = awaitCatalogRequest(socket);
            sendCatalogResponse(socket, detailRequest, map("operations",
                    List.of(map("name", "op.echo", "description", "echo operation"))));
            HttpResponse<String> detailResponse = detailFuture.get(5, TimeUnit.SECONDS);
            assertThat(detailResponse.statusCode()).isEqualTo(200);
            Map<String, Object> detail = jsonMap(detailResponse);
            assertThat(detail).containsKeys("name", "version", "description", "inputSchema", "outputSchema",
                    "sideEffect", "requiredActions", "idempotent", "timeoutMs", "errors", "examples", "metadata");
            assertThat(detail.get("sideEffect")).isNull();
            assertThat(detail.get("timeoutMs")).isNull();
            assertThat(map(detail.get("inputSchema"))).isEmpty();
            assertThat(map(detail.get("outputSchema"))).isEmpty();
            assertThat(listOfStrings(detail.get("requiredActions"))).isEmpty();
            assertThat(listOfStrings(detail.get("errors"))).isEmpty();
            assertThat(listOfStrings(detail.get("examples"))).isEmpty();
            assertThat(detail.get("idempotent")).isEqualTo(false);
        }
    }

    // ---- helpers ----

    private record Agent(String id, String token) {
    }

    private Agent createAgent(boolean listed) throws Exception {
        return createAgent(listed, Map.of());
    }

    private Agent createAgent(boolean listed, Map<String, Object> extra) throws Exception {
        String agentId = "it-" + UUID.randomUUID();
        Map<String, Object> body = map("agentId", agentId, "agentType", "test.type",
                "runtimeRef", "host-1:runtime-7", "displayName", "Agent " + agentId,
                "listed", listed, "metadata", map("owner", "opaque-value"));
        body.putAll(extra);
        HttpResponse<String> created = send("POST", "/api/v1/admin/instances", write(body), adminHeaders());
        assertThat(created.statusCode()).isEqualTo(200);
        HttpResponse<String> credential = send("POST", "/api/v1/admin/instances/" + agentId + "/credentials",
                null, adminHeaders());
        assertThat(credential.statusCode()).isEqualTo(200);
        String token = (String) jsonMap(credential).get("token");
        assertThat(token).isNotBlank();
        return new Agent(agentId, token);
    }

    private String healthOf(String agentId) {
        try {
            return (String) agentDescriptor(agentId).get("health");
        } catch (Exception exception) {
            throw new RuntimeException(exception);
        }
    }

    private Map<String, Object> agentDescriptor(String agentId) throws Exception {
        HttpResponse<String> response = send("GET", "/api/v1/agents/" + agentId, null, Map.of());
        assertThat(response.statusCode()).isEqualTo(200);
        return jsonMap(response);
    }

    private AgentSocket connect(String token) throws Exception {
        return new AgentSocket(token);
    }

    private void assertHandshakeRejected(String token) {
        try (AgentSocket ignored = connect(token)) {
            fail("handshake should be rejected for token");
        } catch (Exception exception) {
            Throwable cause = exception;
            while (cause.getCause() != null) {
                cause = cause.getCause();
            }
            assertThat(cause instanceof WebSocketHandshakeException
                    || String.valueOf(cause.getMessage()).contains("401")).isTrue();
        }
    }

    private HttpResponse<String> post(String path, Map<String, Object> body) throws Exception {
        return send("POST", path, write(body), Map.of());
    }

    private CompletableFuture<HttpResponse<String>> submitAsync(String agentId, Map<String, Object> body) {
        return futureFor(agentId, body);
    }

    private CompletableFuture<HttpResponse<String>> futureFor(String agentId, Map<String, Object> body) {
        HttpRequest request = HttpRequest.newBuilder(URI.create(baseUrl() + "/api/v1/agents/" + agentId + "/commands"))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(write(body)))
                .build();
        return http.sendAsync(request, HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> send(String method, String path, String body, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(baseUrl() + path));
        headers.forEach(builder::header);
        if (body != null) {
            builder.header("Content-Type", "application/json");
        }
        switch (method) {
            case "GET" -> builder.GET();
            case "POST" -> builder.POST(body == null ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(body));
            case "DELETE" -> builder.DELETE();
            default -> throw new IllegalArgumentException(method);
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private String baseUrl() {
        return "http://localhost:" + port;
    }

    private static Map<String, String> adminHeaders() {
        return Map.of("X-Admin-Token", ADMIN_TOKEN);
    }

    private static Map<String, String> callerHeaders(String token) {
        return Map.of("Authorization", "Bearer " + token);
    }

    private CompletableFuture<HttpResponse<String>> helpRequest(String agentId, String query, String token) {
        return helpRequest(agentId, query, token, Map.of());
    }

    private CompletableFuture<HttpResponse<String>> helpRequest(String agentId, String query, String token,
                                                                Map<String, String> extraHeaders) {
        String path = baseUrl() + "/api/v1/agents/" + agentId + "/help" + (query == null ? "" : "?" + query);
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(path)).GET();
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        extraHeaders.forEach(builder::header);
        return http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static Map<String, Object> awaitCatalogRequest(AgentSocket socket) throws Exception {
        Map<String, Object> frame = socket.nextFrame();
        assertThat(frame.get("type")).isEqualTo("catalog.request");
        assertThat(frame.get("requestId")).isNotNull();
        assertThat(frame.get("connectionId")).isEqualTo(socket.connectionId);
        assertThat(((Number) frame.get("epoch")).longValue()).isEqualTo(socket.epoch);
        return frame;
    }

    private static void sendCatalogResponse(AgentSocket socket, Map<String, Object> request,
                                            Map<String, Object> extra) throws Exception {
        Map<String, Object> frame = map("v", 1, "type", "catalog.response",
                "requestId", request.get("requestId"), "connectionId", socket.connectionId,
                "epoch", socket.epoch);
        frame.putAll(extra);
        socket.send(frame);
    }

    private void assertCatalogValidationError(AgentSocket socket, String agentId,
                                              Map<String, Object> responseExtra) throws Exception {
        CompletableFuture<HttpResponse<String>> future = helpRequest(agentId, null, "token-a");
        Map<String, Object> request = awaitCatalogRequest(socket);
        sendCatalogResponse(socket, request, responseExtra);
        HttpResponse<String> response = future.get(5, TimeUnit.SECONDS);
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat((String) map(jsonMap(response).get("error")).get("code")).isEqualTo("E_VALIDATION");
    }

    private static void waitUntil(java.util.function.BooleanSupplier condition) throws Exception {
        long deadline = System.currentTimeMillis() + 5_000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(50);
        }
        throw new AssertionError("condition not met within timeout");
    }

    private static String write(Object value) {
        return MAPPER.writeValueAsString(value);
    }

    private static Map<String, Object> jsonMap(HttpResponse<String> response) {
        return jsonMap(response.body());
    }

    private static Map<String, Object> jsonMap(String body) {
        Map<String, Object> value = MAPPER.readValue(body, new TypeReference<Map<String, Object>>() {
        });
        return value == null ? Map.of() : value;
    }

    private static List<Object> jsonArray(HttpResponse<String> response) {
        List<Object> value = MAPPER.readValue(response.body(), new TypeReference<List<Object>>() {
        });
        return value == null ? List.of() : value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                result.add((Map<String, Object>) map);
            }
        }
        return result;
    }

    @SuppressWarnings("unchecked")
    private static List<String> listOfStrings(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        return (List<String>) list;
    }

    private static Map<String, Object> map(Object... keyValues) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            result.put((String) keyValues[i], keyValues[i + 1]);
        }
        return result;
    }

    private final class AgentSocket implements AutoCloseable {
        private final WebSocket webSocket;
        private final BlockingQueue<Map<String, Object>> frames = new LinkedBlockingQueue<>();
        private final CompletableFuture<Integer> closeCode = new CompletableFuture<>();
        private final AtomicReference<Throwable> closeError = new AtomicReference<>();
        private String connectionId;
        private long epoch;

        AgentSocket(String token) throws Exception {
            try {
                webSocket = http.newWebSocketBuilder()
                        .header("Authorization", "Bearer " + token)
                        .buildAsync(URI.create("ws://localhost:" + port + "/ws/agent-gateway"),
                                new WebSocket.Listener() {
                                    private final StringBuilder buffer = new StringBuilder();

                                    @Override
                                    public void onOpen(WebSocket socket) {
                                        socket.request(1);
                                    }

                                    @Override
                                    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
                                        buffer.append(data);
                                        if (last) {
                                            String text = buffer.toString();
                                            buffer.setLength(0);
                                            frames.add(jsonMap(text));
                                        }
                                        socket.request(1);
                                        return null;
                                    }

                                    @Override
                                    public CompletionStage<?> onClose(WebSocket socket, int statusCode, String reason) {
                                        closeCode.complete(statusCode);
                                        return null;
                                    }

                                    @Override
                                    public void onError(WebSocket socket, Throwable error) {
                                        closeError.set(error);
                                    }
                                }).get(5, TimeUnit.SECONDS);
            } catch (ExecutionException exception) {
                Throwable cause = exception.getCause();
                if (cause instanceof Exception nested) {
                    throw nested;
                }
                throw exception;
            }
        }

        Map<String, Object> hello(String agentId) throws Exception {
            return hello(agentId, Map.of());
        }

        Map<String, Object> hello(String agentId, Map<String, Object> extra) throws Exception {
            Map<String, Object> frame = map("v", 1, "type", "hello", "agentId", agentId,
                    "agentType", "test.type", "runtimeRef", "host-1:runtime-7",
                    "displayName", "Agent " + agentId, "protocolVersion", "v1",
                    "catalogVersion", "v1", "capabilities", map("ops", List.of("op.create", "op.echo")),
                    "metadata", map("owner", "opaque-value"));
            frame.putAll(extra);
            send(frame);
            Map<String, Object> ack = nextFrame();
            if (!"hello.ack".equals(ack.get("type"))) {
                throw new AssertionError("expected hello.ack but got " + ack);
            }
            connectionId = (String) ack.get("connectionId");
            epoch = ((Number) ack.get("epoch")).longValue();
            return ack;
        }

        void send(Map<String, Object> frame) throws Exception {
            webSocket.sendText(write(frame), true).get(5, TimeUnit.SECONDS);
        }

        Map<String, Object> nextFrame() throws Exception {
            Map<String, Object> frame = frames.poll(5, TimeUnit.SECONDS);
            if (frame == null) {
                Throwable error = closeError.get();
                throw new AssertionError("no frame received" + (error == null ? "" : ": " + error), error);
            }
            return frame;
        }

        Map<String, Object> pollFrame(long millis) throws Exception {
            return frames.poll(millis, TimeUnit.MILLISECONDS);
        }

        int awaitClose() throws Exception {
            return closeCode.get(5, TimeUnit.SECONDS);
        }

        void closeQuietly() {
            try {
                if (!webSocket.isOutputClosed()) {
                    webSocket.sendClose(WebSocket.NORMAL_CLOSURE, "done").get(1, TimeUnit.SECONDS);
                }
            } catch (Exception ignored) {
                // best effort
            }
        }

        @Override
        public void close() {
            closeQuietly();
        }
    }
}
