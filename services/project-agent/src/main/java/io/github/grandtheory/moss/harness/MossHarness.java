package io.github.grandtheory.moss.harness;

import java.nio.file.Path;
import java.util.Map;

import io.github.grandtheory.moss.adapter.dsh.DshProcessLauncher;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.WorkspaceFiles;

/**
 * Headless 一次性入口：账号进入 → 归属链 → 真实 DSH 一轮 → 退出。
 *
 * <p>与 {@link MossServe} 共用 {@link MossAssembly}，避免两套 wiring 漂移。
 * 提供数据库配置时走 PG；否则回退到内存 stores，进程退出即丢。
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
        MossConfig config = MossConfig.parse(args, environment);
        if (config.toolGuard().enabled()) {
            throw new IllegalArgumentException("--tool-guard=on 只支持 moss serve");
        }
        String accountId = config.accountId();
        if (accountId == null || accountId.isBlank()) {
            throw new IllegalArgumentException("必须提供 --account");
        }
        String prompt = config.prompt();
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("必须提供要发送的文本");
        }
        try (MossAssembly assembly = MossAssembly.open(config)) {
            TurnResult result = assembly.server().submit(
                    config.tenantId(), config.identityProvider(),
                    accountId, accountId, prompt);
            System.out.println(result.finalText());
            if (!result.succeeded()) {
                System.err.println("status=" + result.status() + " error=" + result.error());
                return 1;
            }
            return 0;
        }
    }

    static ModelProviderCatalog providerCatalog(DshSettings settings) {
        return MossAssembly.providerCatalog(settings);
    }

    static DshProcessLauncher launcher(boolean enforceIsolation) {
        return MossAssembly.launcher(enforceIsolation);
    }

    static WorkspaceFiles workspaceFiles(
            Path storageRoot, Path sharedDshHome, boolean enforceIsolation) {
        return MossAssembly.workspaceFiles(storageRoot, sharedDshHome, enforceIsolation);
    }
}
