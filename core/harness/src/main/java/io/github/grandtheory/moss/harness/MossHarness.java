package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.grandtheory.moss.adapter.dsh.DshRuntimeFactory;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.AgentCatalogService;
import io.github.grandtheory.moss.application.PrincipalService;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.SessionRuntimeLocator;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TenancyService;
import io.github.grandtheory.moss.application.TurnService;
import io.github.grandtheory.moss.application.WorkspaceService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;

/**
 * Headless 入口：账号进入 → 归属链 → 真实 DSH 一轮。
 *
 * <p>v2 仍用内存 stores，进程退出即丢；持久化是 v3。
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
        Map<String, String> options = new LinkedHashMap<>();
        List<String> words = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                if (i + 1 >= args.length) {
                    throw new IllegalArgumentException("缺少参数值: " + args[i]);
                }
                options.put(args[i], args[++i]);
            } else {
                words.add(args[i]);
            }
        }

        String tenantId = options.getOrDefault("--tenant", "t_default");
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

        InMemoryTenantStore tenants = new InMemoryTenantStore(
                new Tenant(tenantId, "Default", TenantStatus.ACTIVE));
        InMemoryPrincipalStore principals = new InMemoryPrincipalStore();
        InMemoryWorkspaceStore workspaces = new InMemoryWorkspaceStore();
        InMemoryAgentCatalog agents = new InMemoryAgentCatalog();
        InMemorySessionStore sessions = new InMemorySessionStore();
        UuidIdGenerator ids = new UuidIdGenerator();

        PrincipalService principalService =
                new PrincipalService(principals, ids, new AtomicUidAllocator(30000));
        WorkspaceService workspaceService = new WorkspaceService(workspaces);
        AgentCatalogService agentService = new AgentCatalogService(agents);
        SessionService sessionService = new SessionService(sessions, ids, Clock.system());
        TenancyService tenancy = new TenancyService(
                tenants, principalService, workspaceService, agentService, sessionService);

        SessionRuntimeLocator locator = new SessionRuntimeLocator(
                sessions, tenants, principals, workspaces, agents, storageRoot);
        SessionKernelRegistry registry =
                new SessionKernelRegistry(new DshRuntimeFactory(settings, locator));
        TurnService turns = new TurnService(registry, ids, Duration.ofMinutes(10));
        try {
            TenancyContext context = tenancy.enter(tenantId, accountId, accountId);
            TurnResult result = turns.run(context, prompt);
            System.out.println(result.finalText());
            if (!result.succeeded()) {
                System.err.println("status=" + result.status() + " error=" + result.error());
                return 1;
            }
            return 0;
        } finally {
            registry.close();
        }
    }

    private static List<String> commandOverride(Map<String, String> options) {
        String command = options.get("--dsh-command");
        if (command == null || command.isBlank()) {
            return List.of();
        }
        return List.of(command.split(","));
    }
}
