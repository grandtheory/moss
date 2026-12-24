package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.AgentDefaults;
import io.github.grandtheory.moss.application.AgentDefinitionService;
import io.github.grandtheory.moss.application.SessionAgentRuntimeLookup;
import io.github.grandtheory.moss.application.SessionModelService;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentDefinitionCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionModelSelectionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;

/** T16：内置三项模型下，CLI/SDK 新会话默认 moss/auto；显式选择只持久化会话，不回写默认。 */
class BuiltInModelSelectionTest {

    private static final String TENANT = "t_default";
    private static final String PRINCIPAL_ID = "p_1";

    @TempDir
    Path tempDir;

    @Test
    void newSessionsDefaultToAutoAndExplicitSelectionsPersistAcrossReopen() {
        ModelProviderCatalog providers = MossAssembly.providerCatalog(new DshSettings(
                "0.2.3-alpha.3", "moss-poc", "moss", "auto",
                tempDir.resolve("dsh-base").toAbsolutePath(), null,
                Duration.ofSeconds(5), Duration.ofSeconds(2), List.of()));

        InMemoryTenantStore tenants = new InMemoryTenantStore();
        InMemoryPrincipalStore principals = new InMemoryPrincipalStore();
        InMemoryWorkspaceStore workspaces = new InMemoryWorkspaceStore();
        InMemoryAgentCatalog agents = new InMemoryAgentCatalog();
        InMemorySessionStore sessions = new InMemorySessionStore();
        InMemoryAgentDefinitionCatalog definitionsStore =
                new InMemoryAgentDefinitionCatalog(agents);
        InMemorySessionModelSelectionStore selections =
                new InMemorySessionModelSelectionStore(sessions);
        AtomicUidAllocator uids = new AtomicUidAllocator(30000);

        tenants.ensure(new Tenant(TENANT, "Default", TenantStatus.ACTIVE));
        Principal principal = principals.saveHumanWithIdentity(
                new Principal(PRINCIPAL_ID, TENANT, PrincipalKind.HUMAN, null, PRINCIPAL_ID,
                        uids.allocate(), PrincipalStatus.ACTIVE),
                new PrincipalIdentity(TENANT, PRINCIPAL_ID, "cli", "acct_1"));
        Workspace workspace = new Workspace(
                "ws_1", TENANT, PRINCIPAL_ID,
                Workspace.relativePathFor(TENANT, PRINCIPAL_ID), WorkspaceStatus.ACTIVE);
        workspaces.save(workspace);
        Agent agent = new Agent(
                "main@p_1", TENANT, PRINCIPAL_ID, AgentKind.MAIN, "main", AgentStatus.ACTIVE);
        agents.save(agent);
        SessionScope scope = new SessionScope(TENANT, PRINCIPAL_ID, "ws_1", "main@p_1");
        Session sessionA = new Session("s_default", scope, SessionStatus.ACTIVE, Instant.now());
        sessions.save(sessionA);
        Session sessionB = new Session("s_switch", scope, SessionStatus.ACTIVE, Instant.now());
        sessions.save(sessionB);

        AgentDefinitionService definitions = new AgentDefinitionService(
                definitionsStore, providers,
                new AgentDefaults(new ModelSelection("moss", "auto", null)));
        SessionAgentRuntimeLookup lookup = new SessionAgentRuntimeLookup(
                sessions, definitions, selections, providers);

        assertThat(lookup.find("s_default")).get()
                .satisfies(config -> assertThat(config.selection())
                        .isEqualTo(new ModelSelection("moss", "auto", null)));

        SessionModelService models = new SessionModelService(
                selections, definitions, lookup, providers, sessionId -> {});
        TenancyContext context = new TenancyContext(
                tenants.find(TENANT).orElseThrow(), principal, workspace, agent, sessionB);
        ModelSelection deepseek = new ModelSelection("deepseek", "deepseek-flash", null);
        assertThat(models.select(context, deepseek)).isEqualTo(deepseek);
        assertThat(lookup.find("s_switch")).get()
                .satisfies(config -> assertThat(config.selection()).isEqualTo(deepseek));
        // 另一个已存在会话与选择后新建的会话仍沿用部署默认 moss/auto：
        // 内置 SessionModelService.select 只写会话选择；DSH Web stock 的默认更新走另一条路径。
        assertThat(lookup.find("s_default")).get()
                .satisfies(config -> assertThat(config.selection())
                        .isEqualTo(new ModelSelection("moss", "auto", null)));
        Session sessionNew = new Session("s_new_after_select", scope, SessionStatus.ACTIVE, Instant.now());
        sessions.save(sessionNew);
        assertThat(lookup.find("s_new_after_select")).get()
                .satisfies(config -> assertThat(config.selection())
                        .isEqualTo(new ModelSelection("moss", "auto", null)));

        // 重新装配同一组 stores：显式选择仍在。
        SessionAgentRuntimeLookup reopened = new SessionAgentRuntimeLookup(
                sessions, definitions, selections, providers);
        assertThat(reopened.find("s_switch")).get()
                .satisfies(config -> assertThat(config.selection()).isEqualTo(deepseek));

        ModelSelection xiaomi = new ModelSelection("xiaomi", "mimo-v2.6-flash", null);
        models.select(context, xiaomi);
        assertThat(reopened.find("s_switch")).get()
                .satisfies(config -> assertThat(config.selection()).isEqualTo(xiaomi));
    }
}
