package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;

/** A1/A7：空库迁移出六张表与关键约束；重复启动不重复迁移。 */
class PostgresMigrationTest extends PostgresTestSupport {

    @Test
    void migratesEmptyDatabaseToSixTables() {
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
                    "workspaces", "agents", "sessions", "flyway_schema_history");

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
                    "agents_one_main", "sessions_one_open", "principal_identities_pkey");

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
                          AND indexname IN ('agents_one_main', 'sessions_one_open')
                        """)) {
                    var rows = statement.executeQuery();
                    while (rows.next()) {
                        indexDefinitions.put(rows.getString(1), rows.getString(2));
                    }
                    return null;
                }
            });
            assertThat(indexDefinitions.get("sessions_one_open"))
                    .contains("status <> 'ENDED'");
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
            assertThat(sessionForeignKeys).isEqualTo(2);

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
                    List.of("tenant_id", "principal_id", "agent_id"));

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
    void migrationIsIdempotent() {
        try (var first = open()) {
            assertThat(history(first)).isEqualTo(1);
        }
        try (var second = open()) {
            assertThat(history(second)).isEqualTo(1);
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

    private static int history(io.github.grandtheory.moss.adapter.postgres.PostgresDatabase database) {
        return database.connections().with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT count(*) FROM flyway_schema_history "
                            + "WHERE version = '1' AND success")) {
                var rows = statement.executeQuery();
                rows.next();
                return rows.getInt(1);
            }
        });
    }
}
