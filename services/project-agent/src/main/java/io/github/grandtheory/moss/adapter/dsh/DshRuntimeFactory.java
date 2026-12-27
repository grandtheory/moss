package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.AgentRuntimeLookup;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.WorkspaceFiles;
import io.github.grandtheory.moss.application.toolguard.IssuedCredential;
import io.github.grandtheory.moss.application.toolguard.ToolGuardCredentials;

/** 本机 DSH 的启动策略：解析归属路径、provision 文件边界、写 patch、起子进程。 */
public final class DshRuntimeFactory implements KernelRuntimeFactory {

    /**
     * DSH 对插件激活失败只打 warning 并继续执行工具；必须等插件写出就绪标记，
     * 否则就会出现“插件没加载、工具裸跑”的 fail-open。
     */
    private static final long PLUGIN_READY_TIMEOUT_MS = 10_000L;
    private static final String READY_FILE = "moss-tool-guard.ready";

    private final DshSettings settings;
    private final RuntimeLocationLookup locations;
    private final AgentRuntimeLookup agentRuntimes;
    private final ModelProviderCatalog providers;
    private final WorkspaceFiles workspaceFiles;
    private final DshProcessLauncher launcher;
    private final ToolGuardCredentials toolGuard;

    public DshRuntimeFactory(DshSettings settings, RuntimeLocationLookup locations,
                             AgentRuntimeLookup agentRuntimes, ModelProviderCatalog providers,
                             WorkspaceFiles workspaceFiles, DshProcessLauncher launcher) {
        this(settings, locations, agentRuntimes, providers, workspaceFiles, launcher,
                ToolGuardCredentials.NOOP);
    }

    public DshRuntimeFactory(DshSettings settings, RuntimeLocationLookup locations,
                             AgentRuntimeLookup agentRuntimes, ModelProviderCatalog providers,
                             WorkspaceFiles workspaceFiles, DshProcessLauncher launcher,
                             ToolGuardCredentials toolGuard) {
        this.settings = settings;
        this.locations = locations;
        this.agentRuntimes = agentRuntimes;
        this.providers = providers;
        this.workspaceFiles = workspaceFiles;
        this.launcher = launcher;
        this.toolGuard = toolGuard == null ? ToolGuardCredentials.NOOP : toolGuard;
    }

    @Override
    public KernelRuntime start(String sessionId) {
        RuntimeLocation location = locations.locate(sessionId)
                .orElseThrow(() -> new IllegalStateException(
                        "找不到 Runtime 路径（会话不存在或归属已停用）: " + sessionId));
        AgentRuntimeConfig config = agentRuntimes.find(sessionId)
                .orElseThrow(() -> new IllegalStateException(
                        "找不到 Agent Runtime 配置: " + sessionId));
        IssuedCredential issued = null;
        try {
            workspaceFiles.provision(location);
            issued = toolGuard.issue(sessionId, location, config).orElse(null);
            Path plugin = issued == null
                    ? null : DshToolGuardPlugin.install(settings.baseHome());
            Path routerPlugin = DshModelRouterPlugin.install(settings.baseHome());
            DshSessionPatch.write(location.patchFile(),
                    DshSessionPatch.render(
                            location, config, providers.list(), plugin, routerPlugin));
            // patch 由网关写入；DSH 以 Principal UID 运行，必须能读。
            Files.setPosixFilePermissions(
                    location.patchFile(), java.nio.file.attribute.PosixFilePermissions
                            .fromString("rw-r--r--"));
            IssuedCredential credential = issued;
            Path readyFile = location.tmpRoot().resolve(READY_FILE);
            if (credential != null) {
                Files.deleteIfExists(readyFile);
            }
            Map<String, String> extraEnvironment = credential == null
                    ? Map.of()
                    : Map.of(
                            "MOSS_TOOL_GUARD_URL", credential.baseUrl(),
                            "MOSS_TOOL_GUARD_TOKEN", credential.token(),
                            "MOSS_TOOL_GUARD_SESSION_ID", sessionId,
                            "MOSS_TOOL_GUARD_READY_FILE", readyFile.toString());
            DshRuntime runtime = DshRuntime.start(
                    settings, location, config, sessionId, launcher, extraEnvironment);
            if (credential != null) {
                awaitPluginReady(runtime, readyFile, sessionId);
            }
            return new DshKernelRuntime(runtime, credential == null
                    ? null
                    : () -> toolGuard.revoke(credential.token()));
        } catch (IOException failure) {
            revoke(issued);
            String message = failure.getMessage() != null
                    && (failure.getMessage().contains("无法建立文件隔离")
                            || failure.getMessage().contains("无法建立内存限额"))
                    ? failure.getMessage()
                    : "启动 DSH 失败: " + sessionId;
            throw new IllegalStateException(message, failure);
        } catch (RuntimeException failure) {
            revoke(issued);
            throw failure;
        }
    }

    /**
     * DSH 对 load/apply 失败的插件只 warning，随后照常执行工具；必须看到插件
     * 自己写出的就绪标记才允许把 Runtime 交给调用方。
     */
    private static void awaitPluginReady(DshRuntime runtime, Path readyFile, String sessionId) {
        long timeoutMs = Long.getLong("moss.toolguard.readyTimeoutMs", PLUGIN_READY_TIMEOUT_MS);
        long deadline = System.nanoTime() + Duration.ofMillis(timeoutMs).toNanos();
        boolean ready = false;
        try {
            while (System.nanoTime() < deadline) {
                if (Files.isRegularFile(readyFile)
                        && Files.readString(readyFile).equals(sessionId)) {
                    ready = true;
                    return;
                }
                if (!runtime.isAlive()) {
                    break;
                }
                Thread.sleep(50);
            }
            throw new IllegalStateException(
                    "Tool Guard 插件未就绪（DSH 可能忽略了插件加载失败）: " + sessionId);
        } catch (IOException failure) {
            throw new IllegalStateException("无法读取 Tool Guard 就绪标记: " + readyFile, failure);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("等待 Tool Guard 插件就绪被中断", interrupted);
        } finally {
            if (!ready) {
                runtime.close();
            }
            try {
                Files.deleteIfExists(readyFile);
            } catch (IOException ignored) {
                // 临时标记；清理失败不改变启动结果。
            }
        }
    }

    /** 启动失败时不能把已签发的 token 留在注册表里。 */
    private void revoke(IssuedCredential credential) {
        if (credential != null) {
            toolGuard.revoke(credential.token());
        }
    }
}
