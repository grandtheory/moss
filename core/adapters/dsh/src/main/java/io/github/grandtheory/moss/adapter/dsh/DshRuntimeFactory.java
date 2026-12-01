package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Files;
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
            DshSessionPatch.write(location.patchFile(),
                    DshSessionPatch.render(location, config, providers.list()));
            // patch 由网关写入；DSH 以 Principal UID 运行，必须能读。
            Files.setPosixFilePermissions(
                    location.patchFile(), java.nio.file.attribute.PosixFilePermissions
                            .fromString("rw-r--r--"));
            issued = toolGuard.issue(sessionId, location, config).orElse(null);
            IssuedCredential credential = issued;
            Map<String, String> extraEnvironment = credential == null
                    ? Map.of()
                    : Map.of(
                            "MOSS_TOOL_GUARD_URL", credential.baseUrl(),
                            "MOSS_TOOL_GUARD_TOKEN", credential.token());
            DshRuntime runtime = DshRuntime.start(
                    settings, location, config, sessionId, launcher, extraEnvironment);
            return new DshKernelRuntime(runtime, credential == null
                    ? null
                    : () -> toolGuard.revoke(credential.token()));
        } catch (IOException failure) {
            revoke(issued);
            String message = failure.getMessage() != null
                    && failure.getMessage().contains("无法建立文件隔离")
                    ? failure.getMessage()
                    : "启动 DSH 失败: " + sessionId;
            throw new IllegalStateException(message, failure);
        } catch (RuntimeException failure) {
            revoke(issued);
            throw failure;
        }
    }

    /** 启动失败时不能把已签发的 token 留在注册表里。 */
    private void revoke(IssuedCredential credential) {
        if (credential != null) {
            toolGuard.revoke(credential.token());
        }
    }
}
