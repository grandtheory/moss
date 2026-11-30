package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.grandtheory.moss.adapter.dsh.DshProcessLauncher;
import io.github.grandtheory.moss.adapter.dsh.DshRuntimeFactory;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.dsh.SameUserLauncher;
import io.github.grandtheory.moss.adapter.dsh.SetprivLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.adapter.postgres.JdbcAgentCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcAgentDefinitionCatalog;
import io.github.grandtheory.moss.adapter.postgres.JdbcPrincipalStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionModelSelectionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcSessionStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcTenantStore;
import io.github.grandtheory.moss.adapter.postgres.JdbcUidAllocator;
import io.github.grandtheory.moss.adapter.postgres.JdbcWorkspaceStore;
import io.github.grandtheory.moss.adapter.postgres.PostgresDatabase;
import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;
import io.github.grandtheory.moss.application.AgentCatalogService;
import io.github.grandtheory.moss.application.AgentDefaults;
import io.github.grandtheory.moss.application.AgentDefinitionService;
import io.github.grandtheory.moss.application.PrincipalService;
import io.github.grandtheory.moss.application.SessionAgentRuntimeLookup;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.SessionRuntimeLocator;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.TurnService;
import io.github.grandtheory.moss.application.WorkspaceService;
import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.PrincipalStore;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.application.port.TransactionRunner;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.UidAllocator;
import io.github.grandtheory.moss.application.port.WorkspaceFiles;
import io.github.grandtheory.moss.application.port.WorkspaceStore;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentDefinitionCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionModelSelectionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.ImmediateTransactions;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;

/**
 * Headless 入口：账号进入 → 归属链 → 真实 DSH 一轮。
 *
 * <p>提供数据库配置时走 PG；否则回退到内存 stores，进程退出即丢。
 */
public final class MossHarness {

    private MossHarness() {
    }

    public static void main(String[] args) {
        int code;
        try {
            code = run(args);
        } catch (RuntimeException failure) {
            System.err.println("moss: " + failure.getMessage());
            Throwable cause = failure.getCause();
            while (cause != null) {
                System.err.println("caused by: " + cause.getClass().getSimpleName()
                        + ": " + cause.getMessage());
                cause = cause.getCause();
            }
            code = 1;
        }
        System.exit(code);
    }

    static int run(String[] args) {
        return run(args, System.getenv());
    }

    static int run(String[] args, Map<String, String> environment) {
        Map<String, String> options = new LinkedHashMap<>();
        List<String> words = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                int equals = args[i].indexOf('=');
                if (equals > 2) {
                    options.put(args[i].substring(0, equals), args[i].substring(equals + 1));
                } else {
                    if (i + 1 >= args.length) {
                        throw new IllegalArgumentException("缺少参数值: " + args[i]);
                    }
                    options.put(args[i], args[++i]);
                }
            } else {
                words.add(args[i]);
            }
        }

        String tenantId = options.getOrDefault("--tenant", "t_default");
        String tenantName = options.getOrDefault("--tenant-name", "Default");
        String identityProvider = options.getOrDefault("--account-provider", "cli");
        String accountId = options.get("--account");
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("必须提供 --account");
        }
        String prompt = options.get("--prompt");
        if (prompt == null) {
            prompt = String.join(" ", words);
        }
        if (prompt.isBlank()) {
            throw new IllegalArgumentException("必须提供要发送的文本");
        }
        Path storageRoot = Path.of(options.getOrDefault(
                "--storage-root", System.getProperty("java.io.tmpdir") + "/moss-v2"));
        if (!storageRoot.isAbsolute()) {
            throw new IllegalArgumentException("--storage-root 必须是绝对路径");
        }
        String isolation = options.getOrDefault("--file-isolation", "required");
        boolean enforceIsolation;
        if ("required".equals(isolation)) {
            enforceIsolation = true;
        } else if ("off".equals(isolation)) {
            enforceIsolation = false;
            System.err.println("WARN 文件隔离已关闭：Runtime 与网关同 UID，不能宣称隔离");
        } else {
            throw new IllegalArgumentException("--file-isolation 只能是 required 或 off");
        }

        Path baseHome = Path.of(options.getOrDefault(
                "--dsh-home", System.getProperty("user.home") + "/.config/moss/dsh-poc"));
        DshSettings settings = new DshSettings(
                options.getOrDefault("--dsh-version", "0.2.3-alpha.2"),
                options.getOrDefault("--dsh-profile", "moss-poc"),
                options.getOrDefault("--provider", "xiaomi"),
                options.getOrDefault("--model", "mimo-v2.6-flash"),
                baseHome,
                options.getOrDefault("--api-key-env", "XIAOMI_API_KEY"),
                Duration.ofSeconds(60),
                Duration.ofSeconds(10),
                commandOverride(options));

        String dbUrl = optionOrEnv(options, "--db-url", "MOSS_DB_URL", environment);
        String dbUser = optionOrEnv(options, "--db-user", "MOSS_DB_USER", environment);
        String dbPassword = options.containsKey("--db-password")
                ? options.get("--db-password")
                : environment.get("MOSS_DB_PASSWORD");
        if (dbPassword != null && dbPassword.isBlank()) {
            dbPassword = null;
        }
        boolean anyDb = dbUrl != null || dbUser != null || dbPassword != null;
        boolean completeDb = dbUrl != null && dbUser != null && !dbUser.isBlank()
                && dbPassword != null;
        if (anyDb && !completeDb) {
            throw new IllegalArgumentException(
                    "数据库配置不完整：--db-url / --db-user / --db-password 必须同时提供");
        }
        int poolSize = Integer.parseInt(options.getOrDefault("--db-pool-size", "10"));

        PostgresDatabase database = null;
        SessionKernelRegistry registry = null;
        try {
            TenantStore tenantStore;
            PrincipalStore principalStore;
            WorkspaceStore workspaceStore;
            AgentCatalog agentStore;
            AgentDefinitionCatalog definitionStore;
            SessionStore sessionStore;
            SessionModelSelectionStore modelSelectionStore;
            UidAllocator uidAllocator;
            TransactionRunner transactions;
            if (completeDb) {
                database = PostgresDatabase.open(
                        new PostgresSettings(dbUrl, dbUser, dbPassword, poolSize));
                var connections = database.connections();
                tenantStore = new JdbcTenantStore(connections);
                principalStore = new JdbcPrincipalStore(connections);
                workspaceStore = new JdbcWorkspaceStore(connections);
                agentStore = new JdbcAgentCatalog(connections);
                definitionStore = new JdbcAgentDefinitionCatalog(connections);
                sessionStore = new JdbcSessionStore(connections);
                modelSelectionStore = new JdbcSessionModelSelectionStore(connections);
                uidAllocator = new JdbcUidAllocator(connections);
                transactions = database.transactions();
            } else {
                tenantStore = new InMemoryTenantStore();
                principalStore = new InMemoryPrincipalStore();
                workspaceStore = new InMemoryWorkspaceStore();
                agentStore = new InMemoryAgentCatalog();
                definitionStore = new InMemoryAgentDefinitionCatalog(agentStore);
                sessionStore = new InMemorySessionStore();
                modelSelectionStore = new InMemorySessionModelSelectionStore(sessionStore);
                uidAllocator = new AtomicUidAllocator(30000);
                transactions = new ImmediateTransactions();
            }
            tenantStore.ensure(new Tenant(tenantId, tenantName, TenantStatus.ACTIVE));
            UuidIdGenerator ids = new UuidIdGenerator();

            PrincipalService principalService =
                    new PrincipalService(principalStore, ids, uidAllocator);
            WorkspaceService workspaceService = new WorkspaceService(workspaceStore);
            AgentCatalogService agentService = new AgentCatalogService(agentStore);
            SessionService sessionService = new SessionService(sessionStore, ids, Clock.system());
            TenancyService tenancy = new TenancyService(
                    tenantStore, principalService, workspaceService, agentService, sessionService,
                    transactions);

            SessionRuntimeLocator locator = new SessionRuntimeLocator(
                    sessionStore, tenantStore, principalStore, workspaceStore, agentStore,
                    storageRoot);
            ModelProviderCatalog providers = providerCatalog(settings);
            AgentDefaults agentDefaults = new AgentDefaults(
                    new ModelSelection(settings.provider(), settings.model(), null));
            AgentDefinitionService definitions = new AgentDefinitionService(
                    definitionStore, providers, agentDefaults);
            SessionAgentRuntimeLookup runtimeLookup = new SessionAgentRuntimeLookup(
                    sessionStore, definitions, modelSelectionStore, providers);
            WorkspaceFiles workspaceFiles = workspaceFiles(
                    storageRoot, settings.baseHome(), enforceIsolation);
            DshProcessLauncher launcher = launcher(enforceIsolation);
            registry = new SessionKernelRegistry(
                    new DshRuntimeFactory(settings, locator, runtimeLookup, providers,
                            workspaceFiles, launcher));
            TurnService turns = new TurnService(registry, ids, Duration.ofMinutes(10));

            TenancyContext context = tenancy.enter(
                    tenantId, identityProvider, accountId, accountId);
            TurnResult result = turns.run(context, prompt);
            System.out.println(result.finalText());
            if (!result.succeeded()) {
                System.err.println("status=" + result.status() + " error=" + result.error());
                return 1;
            }
            return 0;
        } finally {
            if (registry != null) {
                registry.close();
            }
            if (database != null) {
                database.close();
            }
        }
    }

    /**
     * K1 只内置 Xiaomi 一条 Provider；真实 DSH 启动时其它 provider 不能借用小米端点。
     *
     * <p>把任意 {@code --provider} 套进 Xiaomi 描述会把该 provider 的密钥发往小米，
     * 因此默认命令下不匹配时启动前拒绝。{@code --dsh-command} 是测试/自定义注入，
     * 不消费 patch，保留 v2 起的任意 provider 行为。
     */
    static ModelProviderCatalog providerCatalog(DshSettings settings) {
        if (settings.usesDefaultCommand()
                && !StaticModelProviderCatalog.XIAOMI_PROVIDER_ID.equals(settings.provider())) {
            throw new IllegalArgumentException(
                    "K1 只内置 xiaomi Provider；--provider=" + settings.provider()
                            + " 需要部署侧 Provider 描述（后续 Provider 接入单元）");
        }
        return new StaticModelProviderCatalog(List.of(
                StaticModelProviderCatalog.xiaomi(
                        settings.provider(), settings.model(),
                        settings.resolvedApiKeyEnvName())));
    }

    /** 隔离模式到 launcher 的唯一选择点；单测直接钉住，避免 required 静默退化成同 UID。 */
    static DshProcessLauncher launcher(boolean enforceIsolation) {
        return enforceIsolation ? new SetprivLauncher() : new SameUserLauncher();
    }

    static WorkspaceFiles workspaceFiles(
            Path storageRoot, Path sharedDshHome, boolean enforceIsolation) {
        return new PosixWorkspaceFiles(storageRoot, sharedDshHome, enforceIsolation);
    }

    private static String optionOrEnv(
            Map<String, String> options, String option, String env,
            Map<String, String> environment) {
        String value = options.get(option);
        if (value != null) {
            return value;
        }
        String fromEnv = environment.get(env);
        return fromEnv == null || fromEnv.isBlank() ? null : fromEnv;
    }

    private static List<String> commandOverride(Map<String, String> options) {
        String command = options.get("--dsh-command");
        if (command == null || command.isBlank()) {
            return List.of();
        }
        return List.of(command.split(","));
    }
}
