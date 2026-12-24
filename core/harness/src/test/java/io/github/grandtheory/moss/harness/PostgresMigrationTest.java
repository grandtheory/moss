package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcAgentCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcPrincipalStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcUidAllocator;
import io.github.grandtheory.moss.adapter.postgres.JdbcWorkspaceStore;
import io.github.grandtheory.moss.application.AgentCatalogService;
import io.github.grandtheory.moss.application.PrincipalService;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.WorkspaceService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

/** A1/A7：空库迁移出全部表与关键约束；重复启动不重复迁移。 */
class PostgresMigrationTest extends PostgresTestSupport {

    @Test
    void migratesEmptyDatabaseToAllTables() {
        try (var database = open()) {
            List<String> tables = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT table_name FROM information_schema.tables
                        WHERE table_schema = 'public'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> names = new ArrayList<>();
                    while (rows.next()) {
                        names.add(rows.getString(1));
                    }
                    return names;
                }
            });
            assertThat(tables).contains(
                    "tenants", "principals", "principal_identities",
                    "workspaces", "agents", "sessions",
                    "agent_definitions", "session_model_selections",
                    "principal_roles", "principal_tool_grants",
                    "tool_authorizations", "tool_approvals", "tool_dispatches",
                    "web_turns", "portal_events", "flyway_schema_history",
                    "tasks", "attention_items", "attention_policies",
                    "principal_prompt_preferences", "result_packs", "session_events",
                    "notification_pairings", "notification_devices",
                    "notification_events", "notification_deliveries",
                    "assignments", "assignment_deliveries", "assignment_reports");

            List<String> taskColumns = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT column_name FROM information_schema.columns
                        WHERE table_schema = 'public' AND table_name = 'tasks'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> names = new ArrayList<>();
                    while (rows.next()) {
                        names.add(rows.getString(1));
                    }
                    return names;
                }
            });
            assertThat(taskColumns).contains("instructions", "description", "node_id");

            var columnsByTable = new java.util.HashMap<String, List<String>>();
            database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT table_name, column_name FROM information_schema.columns
                        WHERE table_schema = 'public'
                          AND table_name IN ('assignments', 'assignment_deliveries',
                                             'assignment_reports', 'attention_items',
                                             'session_events', 'sessions')
                        """)) {
                    var rows = statement.executeQuery();
                    while (rows.next()) {
                        columnsByTable.computeIfAbsent(rows.getString(1), key -> new ArrayList<>())
                                .add(rows.getString(2));
                    }
                    return null;
                }
            });
            assertThat(columnsByTable.get("assignments"))
                    .contains("assignment_id", "tenant_id", "principal_id", "workspace_id",
                            "node_id", "dispatcher_session_id", "target_session_id",
                            "request_id", "mode", "title", "brief_message_id", "created_at",
                            "cancel_requested_at", "cancelled_at", "cancel_reason")
                    .doesNotContain("status", "stage");
            assertThat(columnsByTable.get("assignment_deliveries"))
                    .contains("assignment_id", "attempt_no", "lease_id", "dispatched_at",
                            "acked_at", "lease_expires_at", "failed_at", "failure_code",
                            "reconciled_at");
            assertThat(columnsByTable.get("assignment_reports"))
                    .contains("assignment_id", "kind", "summary", "artifact_refs",
                            "reported_at", "source_session_id", "source_turn_id", "message_id");
            assertThat(columnsByTable.get("attention_items")).contains("assignment_id");
            assertThat(columnsByTable.get("session_events"))
                    .contains("assignment_id", "source", "message_id");
            assertThat(columnsByTable.get("sessions")).contains("node_id");

            List<String> indexes = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT indexname FROM pg_indexes WHERE schemaname = 'public'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> names = new ArrayList<>();
                    while (rows.next()) {
                        names.add(rows.getString(1));
                    }
                    return names;
                }
            });
            assertThat(indexes).contains(
                    "agents_one_main", "sessions_one_open_main", "sessions_one_open_entry",
                    "principal_identities_pkey", "portal_events_principal_idx",
                    "portal_events_event_idx", "tasks_principal_active_idx",
                    "tasks_principal_archived_idx", "attention_open_idx",
                    "attention_open_dedupe_idx", "attention_policies_pkey",
                    "result_packs_task_idx", "session_events_principal_idx",
                    "notification_pairings_principal_idx",
                    "notification_devices_principal_idx",
                    "notification_events_created_idx",
                    "notification_deliveries_device_idx")
                    .doesNotContain("sessions_one_open", "sessions_one_open_moss");

            List<String> identityKeyColumns = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT kcu.column_name
                        FROM information_schema.table_constraints tc
                        JOIN information_schema.key_column_usage kcu
                          ON kcu.constraint_name = tc.constraint_name
                         AND kcu.constraint_schema = tc.constraint_schema
                        WHERE tc.table_schema = 'public'
                          AND tc.table_name = 'principal_identities'
                          AND tc.constraint_type = 'PRIMARY KEY'
                        ORDER BY kcu.ordinal_position
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> columns = new ArrayList<>();
                    while (rows.next()) {
                        columns.add(rows.getString(1));
                    }
                    return columns;
                }
            });
            assertThat(identityKeyColumns)
                    .containsExactly("tenant_id", "provider", "external_id");

            var indexDefinitions = new java.util.HashMap<String, String>();
            database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT indexname, indexdef FROM pg_indexes
                        WHERE schemaname = 'public'
                          AND indexname IN ('agents_one_main', 'sessions_one_open_main',
                                            'sessions_one_open_entry')
                        """)) {
                    var rows = statement.executeQuery();
                    while (rows.next()) {
                        indexDefinitions.put(rows.getString(1), rows.getString(2));
                    }
                    return null;
                }
            });
            assertThat(indexDefinitions.get("sessions_one_open_main"))
                    .contains("role = 'MAIN'", "status <> 'ENDED'");
            assertThat(indexDefinitions.get("sessions_one_open_entry"))
                    .contains("source = 'MOSS'", "task_id IS NULL", "role = 'WORKER'");
            assertThat(indexDefinitions.get("agents_one_main"))
                    .contains("kind = 'MAIN'");

            List<String> endedAtChecks = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT pg_get_constraintdef(oid) FROM pg_constraint
                        WHERE conname = 'sessions_ended_at'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> definitions = new ArrayList<>();
                    while (rows.next()) {
                        definitions.add(rows.getString(1));
                    }
                    return definitions;
                }
            });
            assertThat(endedAtChecks).hasSize(1);
            assertThat(endedAtChecks.getFirst())
                    .contains("status = 'ENDED'", "ended_at IS NOT NULL");

            List<String> statusChecks = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT pg_get_constraintdef(oid) FROM pg_constraint
                        WHERE conname = 'sessions_status_check'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> definitions = new ArrayList<>();
                    while (rows.next()) {
                        definitions.add(rows.getString(1));
                    }
                    return definitions;
                }
            });
            assertThat(statusChecks).hasSize(1);
            assertThat(statusChecks.getFirst())
                    .contains("'ACTIVE'", "'IDLE'", "'DORMANT'", "'ENDED'");

            int sessionForeignKeys = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT count(*) FROM pg_constraint c
                        JOIN pg_class t ON t.oid = c.conrelid
                        WHERE t.relname = 'sessions' AND c.contype = 'f'
                        """)) {
                    var rows = statement.executeQuery();
                    rows.next();
                    return rows.getInt(1);
                }
            });
            assertThat(sessionForeignKeys).isEqualTo(4);

            var foreignKeyColumns = new java.util.HashMap<String, List<String>>();
            database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT tc.constraint_name, kcu.column_name
                        FROM information_schema.table_constraints tc
                        JOIN information_schema.key_column_usage kcu
                          ON kcu.constraint_name = tc.constraint_name
                         AND kcu.constraint_schema = tc.constraint_schema
                        WHERE tc.table_schema = 'public'
                          AND tc.table_name = 'sessions'
                          AND tc.constraint_type = 'FOREIGN KEY'
                        ORDER BY tc.constraint_name, kcu.ordinal_position
                        """)) {
                    var rows = statement.executeQuery();
                    while (rows.next()) {
                        foreignKeyColumns
                                .computeIfAbsent(rows.getString(1), key -> new ArrayList<>())
                                .add(rows.getString(2));
                    }
                    return null;
                }
            });
            assertThat(foreignKeyColumns.values()).containsExactlyInAnyOrder(
                    List.of("tenant_id", "principal_id", "workspace_id"),
                    List.of("tenant_id", "principal_id", "agent_id"),
                    List.of("task_id"),
                    List.of("parent_session_id"));

            int sequences = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT count(*) FROM pg_class
                        WHERE relkind = 'S' AND relname = 'principal_uid_seq'
                        """)) {
                    var rows = statement.executeQuery();
                    rows.next();
                    return rows.getInt(1);
                }
            });
            assertThat(sequences).isEqualTo(1);
        }
    }

    @Test
    void migratesAgentConfigTablesWithConstraints() {
        try (var database = open()) {
            List<String> definitionForeignKeys = constraintDefinitions(
                    database, "agent_definitions", 'f');
            assertThat(definitionForeignKeys).hasSize(1);
            assertThat(definitionForeignKeys.getFirst())
                    .contains("FOREIGN KEY (tenant_id, principal_id, agent_id)",
                            "REFERENCES agents");

            List<String> personaChecks = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT pg_get_constraintdef(oid) FROM pg_constraint
                        WHERE conname IN (
                            'agent_definitions_persona_prefix_len',
                            'agent_definitions_persona_suffix_len')
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> definitions = new ArrayList<>();
                    while (rows.next()) {
                        definitions.add(rows.getString(1));
                    }
                    return definitions;
                }
            });
            assertThat(personaChecks).hasSize(2)
                    .allSatisfy(definition -> assertThat(definition)
                            .contains("octet_length", "32768"));

            List<String> selectionForeignKeys = constraintDefinitions(
                    database, "session_model_selections", 'f');
            assertThat(selectionForeignKeys).hasSize(1);
            assertThat(selectionForeignKeys.getFirst()).contains("REFERENCES sessions");
        }
    }

    @Test
    void migratesToolGuardTablesWithConstraints() {
        try (var database = open()) {
            List<String> authorizationForeignKeys = constraintDefinitions(
                    database, "tool_authorizations", 'f');
            assertThat(authorizationForeignKeys).isEmpty();
            assertThat(constraintDefinitions(database, "tool_approvals", 'f'))
                    .singleElement()
                    .asString()
                    .contains("FOREIGN KEY (authorization_id)",
                            "REFERENCES tool_authorizations(id)");
            assertThat(constraintDefinitions(database, "tool_dispatches", 'f'))
                    .singleElement()
                    .asString()
                    .contains("REFERENCES tool_authorizations(id)");

            String uniqueAuthorization = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT indexdef FROM pg_indexes
                        WHERE schemaname = 'public' AND indexname = ?
                        """)) {
                    statement.setString(1, "tool_authorizations_turn_id_tool_call_id_key");
                    var rows = statement.executeQuery();
                    return rows.next() ? rows.getString(1) : null;
                }
            });
            assertThat(uniqueAuthorization).contains("UNIQUE", "turn_id", "tool_call_id");

            List<String> guardIndexes = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT indexname FROM pg_indexes
                        WHERE schemaname = 'public'
                          AND indexname IN ('tool_authorizations_approval_idx',
                                            'tool_approvals_authorization_idx')
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> names = new ArrayList<>();
                    while (rows.next()) {
                        names.add(rows.getString(1));
                    }
                    return names;
                }
            });
            assertThat(guardIndexes).containsExactlyInAnyOrder(
                    "tool_authorizations_approval_idx", "tool_approvals_authorization_idx");

            List<String> authorizationColumns = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT column_name FROM information_schema.columns
                        WHERE table_schema = 'public' AND table_name = 'tool_authorizations'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> names = new ArrayList<>();
                    while (rows.next()) {
                        names.add(rows.getString(1));
                    }
                    return names;
                }
            });
            // 审计只落摘要与路径，不落完整参数/凭据。
            assertThat(authorizationColumns).contains("args_digest")
                    .doesNotContain("args", "content", "api_key", "token");
        }
    }

    @Test
    void migrationIsIdempotent() {
        try (var first = open()) {
            assertThat(history(first, "1")).isEqualTo(1);
            assertThat(history(first, "2")).isEqualTo(1);
            assertThat(history(first, "3")).isEqualTo(1);
            assertThat(history(first, "4")).isEqualTo(1);
            assertThat(history(first, "5")).isEqualTo(1);
            assertThat(history(first, "6")).isEqualTo(1);
            assertThat(history(first, "10")).isEqualTo(1);
            assertThat(history(first, "11")).isEqualTo(1);
            assertThat(history(first, "12")).isEqualTo(1);
        }
        try (var second = open()) {
            assertThat(history(second, "1")).isEqualTo(1);
            assertThat(history(second, "2")).isEqualTo(1);
            assertThat(history(second, "3")).isEqualTo(1);
            assertThat(history(second, "4")).isEqualTo(1);
            assertThat(history(second, "5")).isEqualTo(1);
            assertThat(history(second, "6")).isEqualTo(1);
            assertThat(history(second, "10")).isEqualTo(1);
            assertThat(history(second, "11")).isEqualTo(1);
            assertThat(history(second, "12")).isEqualTo(1);
        }
    }

    @Test
    void existingSessionsSurviveRepeatedMigrate() {
        String sessionId;
        try (var database = open()) {
            var connections = database.connections();
            var tenants = new JdbcTenantStore(connections);
            tenants.ensure(new Tenant("t_migrate", "Migrate", TenantStatus.ACTIVE));
            var principalStore = new JdbcPrincipalStore(connections);
            var workspaceStore = new JdbcWorkspaceStore(connections);
            var agentStore = new JdbcAgentCatalog(connections);
            var sessionStore = new JdbcSessionStore(connections);
            var ids = new SequentialIdGenerator();
            var tenancy = new TenancyService(
                    tenants,
                    new PrincipalService(principalStore, ids, new JdbcUidAllocator(connections)),
                    new WorkspaceService(workspaceStore),
                    new AgentCatalogService(agentStore),
                    new SessionService(sessionStore, ids, Clock.system()),
                    database.transactions());
            sessionId = tenancy.enter("t_migrate", "cli", "u_migrate", "Migrate")
                    .session().sessionId();
        }

        try (var database = open()) {
            assertThat(new JdbcSessionStore(database.connections()).find(sessionId)).isPresent();
            assertThat(history(database, "1")).isEqualTo(1);
            assertThat(history(database, "2")).isEqualTo(1);
            assertThat(history(database, "3")).isEqualTo(1);
        }
    }

    @Test
    void tenantEnsureKeepsTheFirstRow() {
        try (var database = open()) {
            JdbcTenantStore tenants = new JdbcTenantStore(database.connections());
            tenants.ensure(new Tenant("t_ensure", "First", TenantStatus.ACTIVE));
            tenants.ensure(new Tenant("t_ensure", "Second", TenantStatus.SUSPENDED));

            assertThat(tenants.find("t_ensure")).get()
                    .extracting(Tenant::name, Tenant::status)
                    .containsExactly("First", TenantStatus.ACTIVE);
        }
    }

    private static List<String> constraintDefinitions(
            io.github.grandtheory.moss.adapter.postgres.PostgresDatabase database,
            String table, char type) {
        return database.connections().with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT pg_get_constraintdef(c.oid) FROM pg_constraint c
                    JOIN pg_class t ON t.oid = c.conrelid
                    WHERE t.relname = ? AND c.contype = ?
                    """)) {
                statement.setString(1, table);
                statement.setString(2, String.valueOf(type));
                var rows = statement.executeQuery();
                List<String> definitions = new ArrayList<>();
                while (rows.next()) {
                    definitions.add(rows.getString(1));
                }
                return definitions;
            }
        });
    }

    private static int history(
            io.github.grandtheory.moss.adapter.postgres.PostgresDatabase database,
            String version) {
        return database.connections().with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT count(*) FROM flyway_schema_history "
                            + "WHERE version = ? AND success")) {
                statement.setString(1, version);
                var rows = statement.executeQuery();
                rows.next();
                return rows.getInt(1);
            }
        });
    }
}
