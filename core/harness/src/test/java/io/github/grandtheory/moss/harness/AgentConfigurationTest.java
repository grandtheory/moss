package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshProcessLauncher;
import io.github.grandtheory.moss.adapter.dsh.DshRuntimeFactory;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.dsh.SameUserLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.application.AgentDefaults;
import io.github.grandtheory.moss.application.AgentDefinitionService;
import io.github.grandtheory.moss.application.KernelSubmissionException;
import io.github.grandtheory.moss.application.SessionAgentRuntimeLookup;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.SessionModelService;
import io.github.grandtheory.moss.application.SessionRuntimeLocator;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.ProviderModel;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.fake.FakeDshMain;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentDefinitionCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionModelSelectionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;

/**
 * K1：Agent 默认配置、Provider 目录与 Session 换模型。
 *
 * <p>T1/T3/T4/T5/T6 在这里用脚本化 DSH 跑通；patch 的具体 YAML 形状由
 * {@code DshSessionPatchTest} 覆盖。
 */
class AgentConfigurationTest {

    private static final String TENANT = "t_default";
    private static final String DEFAULT_PROVIDER = "xiaomi";
    private static final String DEFAULT_MODEL = "mimo-v2.6-flash";

    @TempDir
    Path tempDir;

    @Test
    void selectedProviderFromCatalogReachesPatchAndInitialize() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_t1");
            TenancyContext context = world.context(actor, world.session(actor, "s_t1"));
            world.definitions.update(context, world.definition(actor,
                    new ModelSelection("test-provider", "test-model", "high"), "", ""));

            assertThat(world.run(context, "hello").succeeded()).isTrue();

            String patch = Files.readString(world.patch(actor));
            assertThat(patch).contains("\"xiaomi\":", "\"test-provider\":");
            assertThat(patch).contains("provider: \"test-provider\"", "model: \"test-model\"");
            assertThat(world.invocations(actor))
                    .contains("initialize provider=test-provider model=test-model effort=high");
        }
    }

    @Test
    void twoPrincipalsKeepTheirOwnDefaults() throws Exception {
        try (World world = new World()) {
            Actor alice = world.actor("p_alice");
            Actor bob = world.actor("p_bob");
            TenancyContext aliceContext = world.context(alice, world.session(alice, "s_alice"));
            TenancyContext bobContext = world.context(bob, world.session(bob, "s_bob"));
            world.definitions.update(aliceContext, world.definition(alice,
                    new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null), "直接", ""));
            world.definitions.update(bobContext, world.definition(bob,
                    new ModelSelection("test-provider", "test-model", "low"), "正式", ""));

            world.run(aliceContext, "alice turn");
            world.run(bobContext, "bob turn");

            String alicePatch = Files.readString(world.patch(alice));
            String bobPatch = Files.readString(world.patch(bob));
            assertThat(alicePatch)
                    .contains("provider: \"xiaomi\"", "personaPrefix: \"直接\"")
                    .doesNotContain("personaPrefix: \"正式\"");
            assertThat(bobPatch)
                    .contains("provider: \"test-provider\"", "personaPrefix: \"正式\"")
                    .doesNotContain("personaPrefix: \"直接\"");
            assertThat(world.invocations(alice))
                    .contains("initialize provider=xiaomi model=mimo-v2.6-flash");
            assertThat(world.invocations(bob))
                    .contains("initialize provider=test-provider model=test-model effort=low");
        }
    }

    @Test
    void sessionSwitchRestartsResumesAndSurvivesReopen() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_switch");
            Session session = world.session(actor, "s_switch");
            TenancyContext context = world.context(actor, session);

            assertThat(world.run(context, "first").finalText()).isEqualTo("first");
            assertThat(world.invocations(actor))
                    .contains("initialize provider=xiaomi model=mimo-v2.6-flash");
            assertThat(world.invocations(actor)).doesNotContain("provider=test-provider");

            ModelSelection selected = new ModelSelection("test-provider", "test-model", "high");
            assertThat(world.modelService.select(context, selected)).isEqualTo(selected);
            assertThat(world.selections.find("s_switch")).contains(selected);

            assertThat(world.run(context, "second").finalText()).isEqualTo("second");
            String afterSwitch = world.invocations(actor);
            assertThat(afterSwitch)
                    .contains("initialize provider=test-provider model=test-model effort=high")
                    .contains("resume s_switch");
            assertThat(afterSwitch.lines()
                    .filter(line -> line.startsWith("initialize"))
                    .count()).isEqualTo(2);

            // 新装配、同一份 stores：选择持久化在存储里，重启后仍是 B。
            world.reopen();
            assertThat(world.run(context, "third").finalText()).isEqualTo("third");
            String afterReopen = world.invocations(actor);
            assertThat(afterReopen.lines()
                    .filter(line -> line.startsWith("initialize"))
                    .count()).isEqualTo(3);
            assertThat(afterReopen.lines()
                    .filter(line -> line.startsWith("initialize"))
                    .reduce((first, second) -> second))
                    .hasValueSatisfying(line -> assertThat(line)
                            .contains("provider=test-provider", "model=test-model"));
            // 每次新 Runtime 都 resume 同一个 session。
            assertThat(afterReopen.lines()
                    .filter(line -> line.equals("resume s_switch"))
                    .count()).isEqualTo(3);
        }
    }

    @Test
    void invalidSelectionsFailWithoutStartingOrOverwriting() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_invalid_select");
            TenancyContext context = world.context(actor, world.session(actor, "s_invalid"));
            ModelSelection saved = new ModelSelection("test-provider", "test-model", null);
            world.modelService.select(context, saved);
            int starts = world.launcher.starts.get();

            assertThatThrownBy(() -> world.modelService.select(context,
                    new ModelSelection("ghost-provider", "test-model", null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未知 provider");
            assertThatThrownBy(() -> world.modelService.select(context,
                    new ModelSelection("test-provider", "ghost-model", null)))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("不含模型");
            assertThatThrownBy(() -> world.modelService.select(context,
                    new ModelSelection("test-provider", "test-model", "ultra")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reasoningEffort");

            assertThat(world.launcher.starts).hasValue(starts);
            assertThat(world.selections.find("s_invalid")).contains(saved);
        }
    }

    @Test
    void selectingDuringInFlightTurnDoesNotInterruptIt() throws Exception {
        try (World world = new World("recordSlow")) {
            Actor actor = world.actor("p_inflight");
            TenancyContext context = world.context(actor, world.session(actor, "s_inflight"));
            CompletableFuture<TurnResult> first = world.submit(context, "slow first");
            world.awaitLog(actor, "turn-start slow first");

            ModelSelection selected = new ModelSelection("test-provider", "test-model", null);
            assertThat(world.modelService.select(context, selected)).isEqualTo(selected);

            // 在途轮次还在跑：第二条 prompt 应按 busy 失败，而不是杀掉第一条。
            assertThatThrownBy(() -> world.registry.prompt(
                    World.prompt(context, "second", new CompletableFuture<>())))
                    .isInstanceOf(IllegalStateException.class);

            world.release(actor);
            assertThat(first.get(10, TimeUnit.SECONDS).finalText()).isEqualTo("slow first");
            assertThat(world.invocations(actor).lines()
                    .filter(line -> line.startsWith("initialize"))
                    .count()).isEqualTo(1);

            // 下一轮才关闭旧 Runtime、用新模型重启并 resume。
            assertThat(world.run(context, "second").finalText()).isEqualTo("second");
            String log = world.invocations(actor);
            assertThat(log.lines()
                    .filter(line -> line.startsWith("initialize"))
                    .count()).isEqualTo(2);
            assertThat(log.lines()
                    .filter(line -> line.startsWith("initialize"))
                    .reduce((firstLine, secondLine) -> secondLine))
                    .hasValueSatisfying(line -> assertThat(line)
                            .contains("provider=test-provider"));
            assertThat(log.lines()
                    .filter(line -> line.equals("resume s_inflight"))
                    .count()).isEqualTo(2);
        }
    }

    @Test
    void reselectingSameModelStillForcesRestart() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_reselect");
            TenancyContext context = world.context(actor, world.session(actor, "s_reselect"));
            ModelSelection selection = new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null);

            world.run(context, "first");
            world.modelService.select(context, selection);
            world.run(context, "second");

            assertThat(world.invocations(actor).lines()
                    .filter(line -> line.startsWith("initialize"))
                    .count()).isEqualTo(2);
        }
    }

    @Test
    void invalidStoredSelectionCanBeRepaired() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_repair");
            TenancyContext context = world.context(actor, world.session(actor, "s_repair"));
            world.selections.save("s_repair",
                    new ModelSelection("ghost-provider", "ghost-model", null));

            ModelSelection valid = new ModelSelection("test-provider", "test-model", null);
            assertThat(world.modelService.select(context, valid)).isEqualTo(valid);
            assertThat(world.selections.find("s_repair")).contains(valid);

            assertThat(world.run(context, "hello").succeeded()).isTrue();
            assertThat(world.invocations(actor))
                    .contains("initialize provider=test-provider model=test-model");
        }
    }

    @Test
    void invalidAgentDefaultDoesNotBlockValidSessionOverride() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_bad_default");
            TenancyContext context = world.context(actor, world.session(actor, "s_bad_default"));
            world.definitionsStore.save(world.definition(actor,
                    new ModelSelection("ghost-provider", "ghost-model", null), "", ""));
            world.selections.save("s_bad_default",
                    new ModelSelection("test-provider", "test-model", null));

            assertThat(world.run(context, "hello").succeeded()).isTrue();
            assertThat(world.invocations(actor))
                    .contains("initialize provider=test-provider model=test-model");
        }
    }

    @Test
    void invalidAgentDefaultWithoutOverrideFailsBeforeLaunching() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_bad_default_only");
            TenancyContext context = world.context(
                    actor, world.session(actor, "s_bad_default_only"));
            world.definitionsStore.save(world.definition(actor,
                    new ModelSelection("test-provider", "ghost-model", null), "", ""));
            int starts = world.launcher.starts.get();

            assertThatThrownBy(() -> world.registry.prompt(
                    World.prompt(context, "x", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class)
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
            assertThat(world.launcher.starts).hasValue(starts);
        }
    }

    @Test
    void invalidStoredSelectionFailsBeforeLaunching() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_bad_launch");
            TenancyContext context = world.context(actor, world.session(actor, "s_bad_launch"));
            world.selections.save("s_bad_launch",
                    new ModelSelection("test-provider", "test-model", "ultra"));
            int starts = world.launcher.starts.get();

            assertThatThrownBy(() -> world.registry.prompt(
                    World.prompt(context, "x", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class)
                    .hasRootCauseInstanceOf(IllegalArgumentException.class);
            assertThat(world.launcher.starts).hasValue(starts);
        }
    }

    @Test
    void unknownStoredProviderFailsBeforeLaunching() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_bad_provider");
            TenancyContext context = world.context(actor, world.session(actor, "s_bad_provider"));
            world.selections.save("s_bad_provider",
                    new ModelSelection("ghost-provider", "ghost-model", null));
            int starts = world.launcher.starts.get();

            assertThatThrownBy(() -> world.registry.prompt(
                    World.prompt(context, "x", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class)
                    .hasRootCauseInstanceOf(IllegalStateException.class);
            assertThat(world.launcher.starts).hasValue(starts);
        }
    }

    @Test
    void defaultsApplyWhenNoDefinitionExists() throws Exception {
        try (World world = new World()) {
            Actor actor = world.actor("p_defaults");
            TenancyContext context = world.context(actor, world.session(actor, "s_defaults"));

            AgentDefinition definition = world.definitions.find(context);
            assertThat(definition.defaultModel())
                    .isEqualTo(new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null));
            assertThat(definition.personaPrefix()).isEmpty();
            assertThat(definition.personaSuffix()).isEmpty();

            world.run(context, "hello");

            assertThat(Files.readString(world.patch(actor)))
                    .contains("provider: \"xiaomi\"", "model: \"mimo-v2.6-flash\"",
                            "personaPrefix: \"\"");
        }
    }

    @Test
    void validationAndOwnershipFailBeforeLaunching() throws Exception {
        try (World world = new World()) {
            Actor alice = world.actor("p_owner_a");
            Actor bob = world.actor("p_owner_b");
            TenancyContext aliceContext = world.context(alice, world.session(alice, "s_owner_a"));
            TenancyContext bobContext = world.context(bob, world.session(bob, "s_owner_b"));

            assertThatThrownBy(() -> world.definitions.update(aliceContext,
                    world.definition(bob,
                            new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null), "", "")))
                    .isInstanceOf(TenancyAccessException.class);
            assertThatThrownBy(() -> world.definitions.update(aliceContext,
                    world.definition(alice,
                            new ModelSelection("ghost-provider", "ghost-model", null), "", "")))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("未知 provider");
            assertThatThrownBy(() -> world.modelService.select(
                    new TenancyContext(aliceContext.tenant(), aliceContext.principal(),
                            aliceContext.workspace(), aliceContext.agent(),
                            bobContext.session()),
                    new ModelSelection("test-provider", "test-model", null)))
                    .isInstanceOf(TenancyAccessException.class);
            assertThatThrownBy(() -> world.definitions.find(
                    new TenancyContext(aliceContext.tenant(), aliceContext.principal(),
                            aliceContext.workspace(), aliceContext.agent(),
                            bobContext.session())))
                    .isInstanceOf(TenancyAccessException.class);
            assertThatThrownBy(() -> new ModelSelection(" ", "test-model", null))
                    .isInstanceOf(IllegalArgumentException.class);
            assertThatThrownBy(() -> new AgentRuntimeConfig(
                    world.definition(alice,
                            new ModelSelection("test-provider", "test-model", "ultra"), "", ""),
                    new ModelSelection("test-provider", "test-model", "ultra"),
                    world.testProvider))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("reasoningEffort");

            assertThatThrownBy(() -> new AgentDefinition(
                    TENANT, "p_owner_a", "main@p_owner_a",
                    new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null),
                    "x".repeat(33 * 1024), ""))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("32 KiB");
            assertThatThrownBy(() -> new AgentDefinition(
                    TENANT, "p_owner_a", "main@p_owner_a",
                    new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null),
                    "bad\u0000persona", ""))
                    .isInstanceOf(IllegalArgumentException.class)
                    .hasMessageContaining("控制字符");

            assertThat(world.definitions.find(aliceContext).defaultModel())
                    .isEqualTo(new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null));
            assertThat(world.selections.find("s_owner_a")).isEmpty();
            assertThat(world.launcher.starts).hasValue(0);
        }
    }

    /** 最小可运行世界：内存 stores + 真实 DSH 适配器 + 脚本化 DSH 进程。 */
    private final class World implements AutoCloseable {

        private final ModelProvider xiaomi = TestAgentRuntimes.provider("XIAOMI_API_KEY");
        private final ModelProvider testProvider = new ModelProvider(
                "test-provider", "测试 Provider", "openai-completions",
                "https://example.test/v1", "TEST_API_KEY",
                List.of(new ProviderModel(
                        "test-model", "Test Model", 8_192, List.of("low", "high"))));
        private final ModelProviderCatalog providers =
                new StaticModelProviderCatalog(List.of(xiaomi, testProvider));

        private final InMemoryTenantStore tenants = new InMemoryTenantStore();
        private final InMemoryPrincipalStore principals = new InMemoryPrincipalStore();
        private final InMemoryWorkspaceStore workspaces = new InMemoryWorkspaceStore();
        private final InMemoryAgentCatalog agents = new InMemoryAgentCatalog();
        private final InMemorySessionStore sessions = new InMemorySessionStore();
        private final InMemoryAgentDefinitionCatalog definitionsStore =
                new InMemoryAgentDefinitionCatalog(agents);
        private final InMemorySessionModelSelectionStore selections =
                new InMemorySessionModelSelectionStore(sessions);
        private final AtomicUidAllocator uids = new AtomicUidAllocator(30000);

        private final DshSettings settings;
        private final SessionRuntimeLocator locator;
        private final AgentDefinitionService definitions;
        private final SessionAgentRuntimeLookup lookup;
        private final CountingLauncher launcher = new CountingLauncher();
        private SessionKernelRegistry registry;
        private SessionModelService modelService;

        private World() {
            this("record");
        }

        private World(String scenario) {
            tenants.ensure(new Tenant(TENANT, "Default", TenantStatus.ACTIVE));
            settings = fakeDshSettings(scenario);
            locator = new SessionRuntimeLocator(
                    sessions, tenants, principals, workspaces, agents, tempDir);
            definitions = new AgentDefinitionService(
                    definitionsStore, providers,
                    new AgentDefaults(new ModelSelection(DEFAULT_PROVIDER, DEFAULT_MODEL, null)));
            lookup = new SessionAgentRuntimeLookup(sessions, definitions, selections, providers);
            registry = newRegistry();
            modelService = newModelService();
        }

        private SessionKernelRegistry newRegistry() {
            return new SessionKernelRegistry(new DshRuntimeFactory(
                    settings, locator, lookup, providers,
                    new PosixWorkspaceFiles(tempDir, settings.baseHome(), false), launcher));
        }

        private SessionModelService newModelService() {
            return new SessionModelService(selections, definitions, lookup, providers, registry);
        }

        private void reopen() {
            registry.close();
            registry = newRegistry();
            modelService = newModelService();
        }

        private Actor actor(String principalId) {
            Principal principal = principals.saveHumanWithIdentity(
                    new Principal(principalId, TENANT, PrincipalKind.HUMAN, null, principalId,
                            uids.allocate(), PrincipalStatus.ACTIVE),
                    new PrincipalIdentity(TENANT, principalId, "cli", "acct_" + principalId));
            Workspace workspace = new Workspace(
                    "ws_" + principalId, TENANT, principalId,
                    Workspace.relativePathFor(TENANT, principalId), WorkspaceStatus.ACTIVE);
            workspaces.save(workspace);
            Agent agent = new Agent(
                    "main@" + principalId, TENANT, principalId, AgentKind.MAIN, "main",
                    AgentStatus.ACTIVE);
            agents.save(agent);
            return new Actor(principal, workspace, agent);
        }

        private Session session(Actor actor, String sessionId) {
            SessionScope scope = new SessionScope(
                    TENANT, actor.principal().principalId(),
                    actor.workspace().workspaceId(), actor.agent().agentId());
            return sessions.findOrCreate(scope, sessionId, Instant.now());
        }

        private TenancyContext context(Actor actor, Session session) {
            Tenant tenant = tenants.find(TENANT).orElseThrow();
            return new TenancyContext(
                    tenant, actor.principal(), actor.workspace(), actor.agent(), session);
        }

        private AgentDefinition definition(
                Actor actor, ModelSelection selection, String prefix, String suffix) {
            return new AgentDefinition(
                    TENANT, actor.principal().principalId(), actor.agent().agentId(),
                    selection, prefix, suffix);
        }

        private TurnResult run(TenancyContext context, String text) throws Exception {
            return submit(context, text).get(10, TimeUnit.SECONDS);
        }

        private CompletableFuture<TurnResult> submit(TenancyContext context, String text) {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            KernelPort.Prompt request = prompt(context, text, finished);
            Thread.ofVirtual().start(() -> {
                try {
                    registry.prompt(request);
                } catch (RuntimeException failure) {
                    finished.completeExceptionally(failure);
                }
            });
            return finished;
        }

        private static KernelPort.Prompt prompt(
                TenancyContext context, String text, CompletableFuture<TurnResult> finished) {
            return new KernelPort.Prompt(
                    context.tenant().tenantId(), context.session().sessionId(),
                    context.agent().agentId(), text, finished::complete);
        }

        private void awaitLog(Actor actor, String needle) throws Exception {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < deadline) {
                Path file = logPath(actor);
                if (Files.exists(file) && Files.readString(file).contains(needle)) {
                    return;
                }
                Thread.sleep(20);
            }
            org.assertj.core.api.Assertions.fail("等待 DSH 记录超时: " + needle);
        }

        private Path patch(Actor actor) {
            return tempDir.resolve(actor.workspace().relativePath())
                    .resolve("session-root.patch.yml");
        }

        private Path workspaceDir(Actor actor) {
            return tempDir.resolve(actor.workspace().relativePath()).resolve("workspace");
        }

        private Path logPath(Actor actor) {
            return workspaceDir(actor).resolve("dsh-invocations.log");
        }

        private void release(Actor actor) throws IOException {
            Files.writeString(workspaceDir(actor).resolve("release-turn"), "go");
        }

        private String invocations(Actor actor) throws IOException {
            return Files.readString(logPath(actor));
        }

        @Override
        public void close() {
            registry.close();
        }
    }

    private record Actor(Principal principal, Workspace workspace, Agent agent) {
    }

    private static final class CountingLauncher implements DshProcessLauncher {

        private final AtomicInteger starts = new AtomicInteger();
        private final SameUserLauncher delegate = new SameUserLauncher();

        @Override
        public Process start(List<String> command, Path cwd,
                             java.util.Map<String, String> environment, int osUid)
                throws IOException {
            starts.incrementAndGet();
            return delegate.start(command, cwd, environment, osUid);
        }
    }

    private DshSettings fakeDshSettings(String scenario) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(), "-cp", System.getProperty("java.class.path"),
                FakeDshMain.class.getName(), scenario);
        return new DshSettings(
                "0.2.3-alpha.2", "moss-poc", DEFAULT_PROVIDER, DEFAULT_MODEL,
                tempDir.resolve("dsh-base").toAbsolutePath(), "XIAOMI_API_KEY",
                Duration.ofSeconds(10), Duration.ofSeconds(2), command);
    }
}
