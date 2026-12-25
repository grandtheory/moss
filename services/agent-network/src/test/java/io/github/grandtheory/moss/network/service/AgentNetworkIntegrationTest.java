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
    private static final PostgreSQLContainer<?> POSTGRES =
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

        List<Map<String, Object>> listed = listOfMaps(jsonMap(send("GET", "/api/v1/agents", null, Map.of()))
                .get("items"));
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

    // ---- helpers ----

    private record Agent(String id, String token) {
    }

    private Agent createAgent(boolean listed) throws Exception {
        String agentId = "it-" + UUID.randomUUID();
        Map<String, Object> body = map("agentId", agentId, "agentType", "test.type",
                "runtimeRef", "host-1:runtime-7", "displayName", "Agent " + agentId,
                "listed", listed, "metadata", map("owner", "opaque-value"));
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
            send(map("v", 1, "type", "hello", "agentId", agentId, "agentType", "test.type",
                    "runtimeRef", "host-1:runtime-7", "displayName", "Agent " + agentId,
                    "protocolVersion", "v1", "catalogVersion", "v1",
                    "capabilities", map("ops", List.of("op.create", "op.echo")),
                    "metadata", map("owner", "opaque-value")));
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
