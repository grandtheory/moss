package io.github.grandtheory.moss.harness;

import java.util.UUID;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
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
        SessionStore sessions = new InMemorySessionStore();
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
            public SessionStore sessions() {
                return sessions;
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
