package io.github.grandtheory.moss.harness;

import java.util.UUID;

import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.grandtheory.moss.adapter.postgres.JdbcAgentCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcAgentDefinitionCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcAssignmentStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcAttentionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcNotificationStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcPrincipalStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcPromptPreferencesStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcResultPackStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionEventStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionModelSelectionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTaskStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcUidAllocator;
import io.github.grandtheory.moss.adapter.postgres.JdbcWorkspaceStore;
import io.github.grandtheory.moss.adapter.postgres.PostgresDatabase;
import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;
import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.application.port.AssignmentStore;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.application.port.NotificationStore;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.PromptPreferencesStore;
import io.github.grandtheory.moss.application.port.ResultPackStore;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.application.port.WorkspaceStore;

/** PG 实现跑同一套 store 契约。 */
@Testcontainers(disabledWithoutDocker = true)
class PostgresStoreContractTest extends StoreContractTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16")
                    .withDatabaseName("moss")
                    .withUsername("moss")
                    .withPassword("moss");

    @Override
    protected StoreFixture fixture() {
        PostgresDatabase database = PostgresDatabase.open(new PostgresSettings(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4));
        var connections = database.connections();
        String tenantId = "t_pg_" + UUID.randomUUID().toString().replace("-", "");
        TenantStore tenants = new JdbcTenantStore(connections);
        PrincipalStore principals = new JdbcPrincipalStore(connections);
        WorkspaceStore workspaces = new JdbcWorkspaceStore(connections);
        AgentCatalog agents = new JdbcAgentCatalog(connections);
        AgentDefinitionCatalog definitions = new JdbcAgentDefinitionCatalog(connections);
        SessionStore sessions = new JdbcSessionStore(connections);
        SessionModelSelectionStore modelSelections =
                new JdbcSessionModelSelectionStore(connections);
        TaskStore tasks = new JdbcTaskStore(connections);
        PromptPreferencesStore promptPreferences = new JdbcPromptPreferencesStore(connections);
        AssignmentStore assignments = new JdbcAssignmentStore(connections);
        AttentionStore attention = new JdbcAttentionStore(connections);
        ResultPackStore results = new JdbcResultPackStore(connections);
        NotificationStore notifications = new JdbcNotificationStore(connections);
        SessionEventStore events = new JdbcSessionEventStore(connections);
        UidAllocator uids = new JdbcUidAllocator(connections);
        return new StoreFixture() {
            @Override
            public String tenantId() {
                return tenantId;
            }

            @Override
            public TenantStore tenants() {
                return tenants;
            }

            @Override
            public PrincipalStore principals() {
                return principals;
            }

            @Override
            public WorkspaceStore workspaces() {
                return workspaces;
            }

            @Override
            public AgentCatalog agents() {
                return agents;
            }

            @Override
            public AgentDefinitionCatalog definitions() {
                return definitions;
            }

            @Override
            public SessionStore sessions() {
                return sessions;
            }

            @Override
            public SessionModelSelectionStore modelSelections() {
                return modelSelections;
            }

            @Override
            public TaskStore tasks() {
                return tasks;
            }

            @Override
            public PromptPreferencesStore promptPreferences() {
                return promptPreferences;
            }

            @Override
            public AssignmentStore assignments() {
                return assignments;
            }

            @Override
            public AttentionStore attention() {
                return attention;
            }

            @Override
            public ResultPackStore results() {
                return results;
            }

            @Override
            public NotificationStore notifications() {
                return notifications;
            }

            @Override
            public SessionEventStore events() {
                return events;
            }

            @Override
            public UidAllocator uids() {
                return uids;
            }

            @Override
            public void close() {
                database.close();
            }
        };
    }
}
