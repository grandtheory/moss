package io.github.grandtheory.moss.harness;

import java.util.UUID;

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
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAssignmentStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentDefinitionCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNotificationStore;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemoryPromptPreferencesStore;
import io.github.grandtheory.moss.harness.memory.InMemoryResultPackStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionModelSelectionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;

/** 内存实现跑同一套 store 契约。 */
class MemoryStoreContractTest extends StoreContractTest {

    @Override
    protected StoreFixture fixture() {
        String tenantId = "t_mem_" + UUID.randomUUID().toString().replace("-", "");
        TenantStore tenants = new InMemoryTenantStore();
        PrincipalStore principals = new InMemoryPrincipalStore();
        WorkspaceStore workspaces = new InMemoryWorkspaceStore();
        AgentCatalog agents = new InMemoryAgentCatalog();
        AgentDefinitionCatalog definitions = new InMemoryAgentDefinitionCatalog(agents);
        SessionStore sessions = new InMemorySessionStore();
        SessionModelSelectionStore modelSelections =
                new InMemorySessionModelSelectionStore(sessions);
        TaskStore tasks = new InMemoryTaskStore();
        PromptPreferencesStore promptPreferences = new InMemoryPromptPreferencesStore();
        AssignmentStore assignments = new InMemoryAssignmentStore(sessions);
        AttentionStore attention = new InMemoryAttentionStore();
        ResultPackStore results = new InMemoryResultPackStore();
        NotificationStore notifications = new InMemoryNotificationStore();
        SessionEventStore events = new InMemorySessionEventStore();
        UidAllocator uids = new AtomicUidAllocator(30000);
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
            }
        };
    }
}
