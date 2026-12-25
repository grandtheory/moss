package io.github.grandtheory.moss.network.service.adapter.postgres;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.grandtheory.moss.network.service.application.CredentialService;
import io.github.grandtheory.moss.network.service.domain.AgentCommand;
import io.github.grandtheory.moss.network.service.domain.AgentConnection;
import io.github.grandtheory.moss.network.service.domain.AgentCredential;
import io.github.grandtheory.moss.network.service.domain.AgentGateway;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import io.github.grandtheory.moss.network.service.domain.AgentRelation;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.AuditRecord;
import io.github.grandtheory.moss.network.service.domain.CommandStatus;
import io.github.grandtheory.moss.network.service.domain.ConnectionState;
import io.github.grandtheory.moss.network.service.domain.GatewayStatus;
import io.github.grandtheory.moss.network.service.domain.RelationStatus;
import io.github.grandtheory.moss.network.service.domain.RelationType;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

class AgentNetworkDatabaseTest {
    private static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>(DockerImageName.parse("postgres:16"));

    static {
        POSTGRES.start();
    }

    private static AgentNetworkDatabase database;
    private static JdbcAgentDirectory directory;
    private static JdbcCredentialStore credentials;
    private static JdbcGatewayStore gateways;
    private static JdbcConnectionStore connections;
    private static JdbcCommandStore commands;
    private static JdbcRelationStore relations;
    private static JdbcAuditStore audits;

    @BeforeAll
    static void openDatabase() {
        database = AgentNetworkDatabase.open(settings());
        directory = new JdbcAgentDirectory(database.jdbc());
        credentials = new JdbcCredentialStore(database.jdbc());
        gateways = new JdbcGatewayStore(database.jdbc());
        connections = new JdbcConnectionStore(database.jdbc(), database.transactions());
        commands = new JdbcCommandStore(database.jdbc(), database.transactions());
        relations = new JdbcRelationStore(database.jdbc());
        audits = new JdbcAuditStore(database.jdbc());
    }

    @AfterAll
    static void closeDatabase() {
        if (database != null) {
            database.close();
        }
    }

    private static AgentNetworkSettings settings() {
        return new AgentNetworkSettings(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    @Test
    void migrationCreatesOnlyAgentNetworkTables() {
        List<String> tables = database.jdbc().queryForList("""
                SELECT table_name FROM information_schema.tables
                WHERE table_schema = 'agent_network' ORDER BY table_name
                """, String.class);
        assertThat(tables).contains(
                "agent_instances", "agent_relations", "agent_instance_credentials", "agent_gateways",
                "agent_connections", "agent_commands", "agent_audit");
        assertThat(tables).doesNotContain(
                "network_nodes", "network_node_links", "node_connections", "network_node_credentials",
                "agent_grants", "agent_delegations");
        Integer columns = database.jdbc().queryForObject("""
                SELECT COUNT(*) FROM information_schema.columns
                WHERE table_schema = 'agent_network' AND table_name = 'agent_instances'
                  AND column_name IN ('owner_subject_id', 'visibility', 'health', 'last_heartbeat_at')
                """, Integer.class);
        assertThat(columns).isZero();
    }

    @Test
    void reopeningDatabaseDoesNotRepeatMigration() {
        try (AgentNetworkDatabase second = AgentNetworkDatabase.open(settings())) {
            assertThat(second.jdbc().queryForObject("SELECT 1", Integer.class)).isEqualTo(1);
        }
        Integer applied = database.jdbc().queryForObject("""
                SELECT COUNT(*) FROM agent_network.flyway_schema_history
                WHERE version = '1' AND success
                """, Integer.class);
        assertThat(applied).isEqualTo(1);
    }

    @Test
    void directoryCredentialAndGatewayStoresPersistJsonbAndTimestamps() {
        Instant now = Instant.parse("2026-12-25T12:00:00Z");
        String agentId = "agent-" + UUID.randomUUID();
        AgentInstance instance = new AgentInstance(agentId, null, "host-1:runtime-1", "Agent",
                "v1", "cat-1", Map.of("ops", List.of("op.create")), true, now, now, null,
                Map.of("owner", "is-opaque"));
        directory.register(instance);
        assertThat(directory.find(agentId)).get().satisfies(found -> {
            assertThat(found.agentType()).isNull();
            assertThat(found.listed()).isTrue();
            assertThat(found.capabilitySummary()).containsKey("ops");
            assertThat(found.metadata()).containsEntry("owner", "is-opaque");
        });
        AgentInstance listed = instance.withListed(false, now.plusSeconds(1));
        directory.update(listed);
        assertThat(directory.find(agentId)).get().extracting(AgentInstance::listed).isEqualTo(false);

        String hash = CredentialService.hash("raw-token-" + agentId);
        AgentCredential credential = new AgentCredential("cred-" + UUID.randomUUID(), agentId, hash,
                now, null, null, null);
        credentials.save(credential);
        assertThat(credentials.findByTokenHash(hash)).get().extracting(AgentCredential::credentialId)
                .isEqualTo(credential.credentialId());
        assertThat(credentials.markUsed(credential.credentialId(), now.plusSeconds(2))).isTrue();
        assertThat(credentials.findByTokenHash(hash)).get().extracting(AgentCredential::lastUsedAt)
                .isEqualTo(now.plusSeconds(2));
        credentials.update(credential.revoked(now.plusSeconds(3)));
        assertThat(credentials.markUsed(credential.credentialId(), now.plusSeconds(4))).isFalse();

        String gatewayId = "gw-" + UUID.randomUUID();
        gateways.save(new AgentGateway(gatewayId, "v1", "wss://gateway", Map.of("streams", "v1"),
                GatewayStatus.ACTIVE, now, now, null, Map.of("zone", "test")));
        assertThat(gateways.find(gatewayId)).get().satisfies(found -> {
            assertThat(found.status()).isEqualTo(GatewayStatus.ACTIVE);
            assertThat(found.capabilities()).containsEntry("streams", "v1");
        });
    }

    @Test
    void connectionOpenIsAtomicAndEpochFencingClosesOldRows() {
        Instant now = Instant.parse("2026-12-25T12:00:00Z");
        String agentId = registerAgent("conn");
        String gatewayId = "gw-" + UUID.randomUUID();
        gateways.save(new AgentGateway(gatewayId, "v1", null, Map.of(), GatewayStatus.ACTIVE, now, now, null, Map.of()));

        var first = connections.open(agentId, gatewayId, "v1", now);
        assertThat(first.epoch()).isEqualTo(1);
        assertThat(connections.current(agentId)).get().extracting(AgentConnection::connectionId)
                .isEqualTo(first.connectionId());

        var second = connections.open(agentId, gatewayId, "v1", now.plusSeconds(5));
        assertThat(second.epoch()).isEqualTo(2);
        AgentConnection old = connections.findById(first.connectionId()).orElseThrow();
        assertThat(old.state()).isEqualTo(ConnectionState.CLOSED);
        assertThat(old.closeReason()).isEqualTo("SUPERSEDED");
        assertThat(connections.current(agentId)).get().extracting(AgentConnection::connectionId)
                .isEqualTo(second.connectionId());

        // Old connectionId+epoch cannot close the new active connection.
        connections.close(first.connectionId(), first.epoch(), now.plusSeconds(6), "HEARTBEAT_TIMEOUT");
        assertThat(connections.current(agentId)).isPresent();
        connections.close(second.connectionId(), second.epoch(), now.plusSeconds(7), "RUNTIME_STOPPED");
        assertThat(connections.current(agentId)).isEmpty();
        assertThat(database.jdbc().queryForObject(
                "SELECT COUNT(*) FROM agent_connections WHERE agent_id = ? AND state = 'CONNECTED'",
                Integer.class, agentId)).isZero();
    }

    @Test
    void commandAggregateCompletionIsAtomicAndTerminalIsImmutable() {
        Instant now = Instant.parse("2026-12-25T12:00:00Z");
        String agentId = registerAgent("cmd");
        AgentCommand first = command("cmd-" + UUID.randomUUID(), agentId, "corr-1", "idem-1", now);
        AgentCommand second = command("cmd-" + UUID.randomUUID(), agentId, "corr-1", "idem-2", now);
        commands.save(first);
        commands.save(second);
        commands.completeAll(List.of(first.commandId(), second.commandId()), CommandStatus.SUCCEEDED,
                "res-1", null, now.plusSeconds(1));
        AgentCommand completed = commands.findById(first.commandId()).orElseThrow();
        assertThat(completed.status()).isEqualTo(CommandStatus.SUCCEEDED);
        assertThat(completed.resultRef()).isEqualTo("res-1");
        assertThat(commands.findById(second.commandId()).orElseThrow().status()).isEqualTo(CommandStatus.SUCCEEDED);

        commands.completeAll(List.of(first.commandId()), CommandStatus.FAILED, "res-2", "E_X", now.plusSeconds(2));
        AgentCommand unchanged = commands.findById(first.commandId()).orElseThrow();
        assertThat(unchanged.status()).isEqualTo(CommandStatus.SUCCEEDED);
        assertThat(unchanged.resultRef()).isEqualTo("res-1");
        assertThat(unchanged.errorCode()).isNull();
        assertThat(commands.findByIds(List.of(first.commandId(), second.commandId()))).hasSize(2);
    }

    @Test
    void relationAndAuditStoresPersistAndRevoke() {
        Instant now = Instant.parse("2026-12-25T12:00:00Z");
        String from = registerAgent("rel-from");
        String to = registerAgent("rel-to");
        String relationId = "rel-" + UUID.randomUUID();
        AgentRelation relation = new AgentRelation(relationId, RelationType.PARENT_OF, from, to,
                RelationStatus.ACTIVE, Map.of("note", "topology-only"), now, now, null);
        relations.save(relation);
        relations.update(relation.withStatus(RelationStatus.REVOKED, now.plusSeconds(1)));
        AgentRelation revoked = relations.findById(relationId).orElseThrow();
        assertThat(revoked.status()).isEqualTo(RelationStatus.REVOKED);
        assertThat(revoked.revokedAt()).isEqualTo(now.plusSeconds(1));
        assertThat(relations.listByAgent(from)).hasSize(1);

        audits.append(new AuditRecord(null, now, "TEST_ACTION", AuditDecision.ACCEPTED, null,
                "caller-a", from, null, null, null, "API", "127.0.0.1", "req-1", Map.of("k", "v")));
        assertThat(audits.list()).anySatisfy(record -> {
            assertThat(record.action()).isEqualTo("TEST_ACTION");
            assertThat(record.source()).isEqualTo("API");
            assertThat(record.metadata()).containsEntry("k", "v");
        });
    }

    private String registerAgent(String prefix) {
        Instant now = Instant.parse("2026-12-25T12:00:00Z");
        String agentId = prefix + "-" + UUID.randomUUID();
        directory.register(new AgentInstance(agentId, null, null, prefix, "v1", "v1", Map.of(),
                true, now, now, null, Map.of()));
        return agentId;
    }

    private static AgentCommand command(String id, String targetAgentId, String correlationId,
                                        String idempotencyKey, Instant now) {
        return new AgentCommand(id, correlationId, idempotencyKey, "caller-a", null, targetAgentId,
                "op.test", "hash", CommandStatus.ROUTED, null, null, 1, "conn-1", 1L,
                now, now, null, null, now.plusSeconds(30));
    }
}
