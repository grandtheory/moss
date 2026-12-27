package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.util.ArrayList;
import java.util.List;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcAgentCatalog;
import io.github.grandtheory.moss.adapter.postgres.PostgresDatabase;
import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;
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
                    "assignments", "assignment_deliveries", "assignment_reports",
                    "nodes", "node_bindings", "node_pairing_codes",
                    "principal_node_preferences", "confirmation_proposals", "main_wakeups");
            assertThat(tables).hasSize(35);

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
            assertThat(taskColumns).contains("instructions", "description", "node_id", "project_dir");
            var v38Columns = new java.util.HashMap<String, List<String>>();
            database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT table_name, column_name FROM information_schema.columns
                        WHERE table_schema = 'public'
                          AND table_name IN ('nodes', 'node_bindings', 'node_pairing_codes',
                                             'principal_node_preferences',
                                             'confirmation_proposals', 'main_wakeups')
                        """)) {
                    var rows = statement.executeQuery();
                    while (rows.next()) {
                        v38Columns.computeIfAbsent(rows.getString(1), key -> new ArrayList<>())
                                .add(rows.getString(2));
                    }
                }
                return null;
            });
            assertThat(v38Columns.get("nodes")).contains(
                    "node_id", "node_name", "node_token_hash", "moss_home", "last_seen_at", "revoked_at");
            assertThat(v38Columns.get("confirmation_proposals")).contains(
                    "proposal_id", "main_session_id", "kind", "status", "payload",
                    "confirm_token_hash", "claim_id", "lease_until", "result");
            assertThat(v38Columns.get("main_wakeups")).contains(
                    "wakeup_id", "main_session_id", "assignment_id", "report_id",
                    "status", "claim_id", "lease_until");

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
            assertThat(columnsByTable.get("sessions"))
                    .contains("node_id", "title", "last_read_seq");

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
                    "notification_deliveries_device_idx",
                    "assignments_target_idx", "assignments_dispatcher_idx",
                    "assignments_workspace_idx",
                    "assignment_deliveries_assignment_idx",
                    "assignment_reports_assignment_idx",
                    "attention_assignment_idx", "session_events_assignment_idx")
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

            List<String> readSeqChecks = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT pg_get_constraintdef(oid) FROM pg_constraint
                        WHERE conname = 'sessions_last_read_seq_non_negative'
                        """)) {
                    var rows = statement.executeQuery();
                    List<String> definitions = new ArrayList<>();
                    while (rows.next()) {
                        definitions.add(rows.getString(1));
                    }
                    return definitions;
                }
            });
            assertThat(readSeqChecks).hasSize(1);
            assertThat(readSeqChecks.getFirst()).contains("last_read_seq >= 0");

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

            assertThat(constraintDefinitions(database, "attention_items", 'f'))
                    .anySatisfy(definition -> assertThat(definition)
                            .contains("FOREIGN KEY (assignment_id)", "REFERENCES assignments"));
            String attentionNullable = database.connections().with(connection -> {
                try (var statement = connection.prepareStatement("""
                        SELECT is_nullable FROM information_schema.columns
                        WHERE table_schema = 'public' AND table_name = 'attention_items'
                          AND column_name = 'assignment_id'
                        """)) {
                    var rows = statement.executeQuery();
                    assertThat(rows.next()).isTrue();
                    return rows.getString(1);
                }
            });
            assertThat(attentionNullable).isEqualTo("YES");
            for (String table : List.of("session_events", "assignment_deliveries",
                    "assignment_reports")) {
                assertThat(constraintDefinitions(database, table, 'f'))
                        .anySatisfy(definition -> assertThat(definition)
                                .contains("FOREIGN KEY (assignment_id)",
                                        "REFERENCES assignments"));
            }
            assertThat(constraintDefinitions(database, "assignments", 'f'))
                    .anySatisfy(definition -> assertThat(definition)
                            .contains("FOREIGN KEY (dispatcher_session_id)",
                                    "REFERENCES sessions"))
                    .anySatisfy(definition -> assertThat(definition)
                            .contains("FOREIGN KEY (target_session_id)",
                                    "REFERENCES sessions"));
            assertThat(constraintDefinitions(database, "assignment_reports", 'c'))
                    .anySatisfy(definition -> {
                        var values = new ArrayList<String>();
                        var matcher = java.util.regex.Pattern.compile("'([^']+)'")
                                .matcher(definition);
                        while (matcher.find()) {
                            values.add(matcher.group(1));
                        }
                        assertThat(values).containsExactlyInAnyOrder(
                                "progress", "waiting", "ready", "blocked", "failed", "dropped");
                    });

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
            assertThat(history(first, "7")).isEqualTo(1);
            assertThat(history(first, "8")).isEqualTo(1);
            assertThat(history(first, "9")).isEqualTo(1);
            assertThat(history(first, "10")).isEqualTo(1);
            assertThat(history(first, "11")).isEqualTo(1);
            assertThat(history(first, "12")).isEqualTo(1);
            assertThat(history(first, "13")).isEqualTo(1);
            assertThat(history(first, "14")).isEqualTo(1);
            assertThat(history(first, "15")).isEqualTo(1);
            assertThat(history(first, "16")).isEqualTo(1);
        }
        try (var second = open()) {
            assertThat(history(second, "1")).isEqualTo(1);
            assertThat(history(second, "2")).isEqualTo(1);
            assertThat(history(second, "3")).isEqualTo(1);
            assertThat(history(second, "4")).isEqualTo(1);
            assertThat(history(second, "5")).isEqualTo(1);
            assertThat(history(second, "6")).isEqualTo(1);
            assertThat(history(second, "7")).isEqualTo(1);
            assertThat(history(second, "8")).isEqualTo(1);
            assertThat(history(second, "9")).isEqualTo(1);
            assertThat(history(second, "10")).isEqualTo(1);
            assertThat(history(second, "11")).isEqualTo(1);
            assertThat(history(second, "12")).isEqualTo(1);
            assertThat(history(second, "13")).isEqualTo(1);
            assertThat(history(second, "14")).isEqualTo(1);
            assertThat(history(second, "15")).isEqualTo(1);
            assertThat(history(second, "16")).isEqualTo(1);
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
    void v13MigratesLegacyV12RowsWithDefaults() throws Exception {
        String baseUrl = POSTGRES.getJdbcUrl();
        String legacyUrl = baseUrl.substring(0, baseUrl.lastIndexOf('/') + 1) + "legacy_v12";
        try (Connection admin = DriverManager.getConnection(
                baseUrl, POSTGRES.getUsername(), POSTGRES.getPassword())) {
            try (var statement = admin.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS legacy_v12 WITH (FORCE)");
                statement.execute("CREATE DATABASE legacy_v12");
            }
        }
        try {
            Flyway.configure()
                    .dataSource(legacyUrl, POSTGRES.getUsername(), POSTGRES.getPassword())
                    .locations("classpath:db/migration")
                    .target("12")
                    .load()
                    .migrate();
            try (Connection connection = DriverManager.getConnection(
                    legacyUrl, POSTGRES.getUsername(), POSTGRES.getPassword())) {
                connection.setAutoCommit(true);
                try (var statement = connection.createStatement()) {
                    try (var rows = statement.executeQuery(
                            "SELECT count(*) FROM flyway_schema_history WHERE version = '13'")) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getInt(1)).isZero();
                    }
                    try (var rows = statement.executeQuery(
                            "SELECT count(*) FROM flyway_schema_history WHERE version = '12'")) {
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getInt(1)).isEqualTo(1);
                    }
                    statement.execute("""
                            INSERT INTO tenants (tenant_id, name, status)
                            VALUES ('t_v12', 'Legacy', 'ACTIVE')
                            """);
                    statement.execute("""
                            INSERT INTO principals
                                (principal_id, tenant_id, kind, display_name, os_uid, status)
                            VALUES ('p_v12', 't_v12', 'HUMAN', 'Legacy', 31001, 'ACTIVE')
                            """);
                    statement.execute("""
                            INSERT INTO workspaces
                                (workspace_id, tenant_id, principal_id, relative_path, status)
                            VALUES ('ws_v12', 't_v12', 'p_v12', 'principals/p_v12', 'ACTIVE')
                            """);
                    statement.execute("""
                            INSERT INTO agents
                                (agent_id, tenant_id, principal_id, kind, display_name, status)
                            VALUES ('a_v12', 't_v12', 'p_v12', 'MAIN', 'Main', 'ACTIVE')
                            """);
                    statement.execute("""
                            INSERT INTO tasks
                                (task_id, tenant_id, principal_id, workspace_id, title, relative_path)
                            VALUES ('t_task_v12', 't_v12', 'p_v12', 'ws_v12', 'Legacy',
                                    'tasks/t_task_v12')
                            """);
                    statement.execute("""
                            INSERT INTO sessions
                                (session_id, tenant_id, principal_id, workspace_id, agent_id,
                                 status, last_active_at, role, task_id, parent_session_id)
                            VALUES ('s_v12_main', 't_v12', 'p_v12', 'ws_v12', 'a_v12',
                                    'ACTIVE', now(), 'MAIN', NULL, NULL)
                            """);
                    statement.execute("""
                            INSERT INTO sessions
                                (session_id, tenant_id, principal_id, workspace_id, agent_id,
                                 status, last_active_at, role, task_id, parent_session_id)
                            VALUES ('s_v12', 't_v12', 'p_v12', 'ws_v12', 'a_v12',
                                    'ACTIVE', now(), 'WORKER', 't_task_v12', 's_v12_main')
                            """);
                    statement.execute("""
                            INSERT INTO attention_items
                                (attention_id, tenant_id, principal_id, task_id, session_id,
                                 kind, state, title)
                            VALUES ('att_v12', 't_v12', 'p_v12', 't_task_v12', 's_v12',
                                    'CLARIFICATION', 'OPEN', 'legacy attention')
                            """);
                    statement.execute("""
                            INSERT INTO session_events
                                (event_id, tenant_id, principal_id, task_id, session_id,
                                 type, payload, occurred_at)
                            VALUES ('evt_v12', 't_v12', 'p_v12', 't_task_v12', 's_v12',
                                    'TURN_ENDED', '{}'::jsonb, now())
                            """);
                }
            }
            try (PostgresDatabase database = PostgresDatabase.open(
                    new PostgresSettings(legacyUrl, POSTGRES.getUsername(),
                            POSTGRES.getPassword(), 2))) {
                database.connections().with(connection -> {
                    try (var statement = connection.prepareStatement("""
                            SELECT node_id FROM tasks WHERE task_id = 't_task_v12'
                            """)) {
                        var rows = statement.executeQuery();
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isEqualTo("server");
                    }
                    for (String sessionId : List.of("s_v12", "s_v12_main")) {
                        try (var statement = connection.prepareStatement("""
                                SELECT node_id FROM sessions WHERE session_id = ?
                                """)) {
                            statement.setString(1, sessionId);
                            var rows = statement.executeQuery();
                            assertThat(rows.next()).isTrue();
                            assertThat(rows.getString(1)).isEqualTo("server");
                        }
                    }
                    try (var statement = connection.prepareStatement("""
                            SELECT assignment_id, source, message_id
                            FROM session_events WHERE event_id = 'evt_v12'
                            """)) {
                        var rows = statement.executeQuery();
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString("assignment_id")).isNull();
                        assertThat(rows.getString("source")).isEqualTo("SYSTEM");
                        assertThat(rows.getString("message_id")).isNull();
                    }
                    try (var statement = connection.prepareStatement("""
                            SELECT assignment_id FROM attention_items
                            WHERE attention_id = 'att_v12'
                            """)) {
                        var rows = statement.executeQuery();
                        assertThat(rows.next()).isTrue();
                        assertThat(rows.getString(1)).isNull();
                    }
                    return null;
                });
                assertThat(history(database, "12")).isEqualTo(1);
                assertThat(history(database, "13")).isEqualTo(1);
                assertThat(new JdbcSessionStore(database.connections()).find("s_v12")).get()
                        .extracting(session -> session.nodeId()).isEqualTo("server");
                assertThat(new JdbcSessionStore(database.connections()).find("s_v12_main")).get()
                        .extracting(session -> session.nodeId()).isEqualTo("server");
            }
        } finally {
            try (Connection admin = DriverManager.getConnection(
                    baseUrl, POSTGRES.getUsername(), POSTGRES.getPassword());
                 var statement = admin.createStatement()) {
                statement.execute("DROP DATABASE IF EXISTS legacy_v12 WITH (FORCE)");
            }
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
