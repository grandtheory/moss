package io.github.grandtheory.moss.adapter.dsh;

import java.io.IOException;
import java.nio.file.Files;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.AgentRuntimeLookup;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.WorkspaceFiles;

/** 本机 DSH 的启动策略：解析归属路径、provision 文件边界、写 patch、起子进程。 */
public final class DshRuntimeFactory implements KernelRuntimeFactory {

    private final DshSettings settings;
    private final RuntimeLocationLookup locations;
    private final AgentRuntimeLookup agentRuntimes;
    private final ModelProviderCatalog providers;
    private final WorkspaceFiles workspaceFiles;
    private final DshProcessLauncher launcher;

    public DshRuntimeFactory(DshSettings settings, RuntimeLocationLookup locations,
                             AgentRuntimeLookup agentRuntimes, ModelProviderCatalog providers,
                             WorkspaceFiles workspaceFiles, DshProcessLauncher launcher) {
        this.settings = settings;
        this.locations = locations;
        this.agentRuntimes = agentRuntimes;
        this.providers = providers;
        this.workspaceFiles = workspaceFiles;
        this.launcher = launcher;
    }

    @Override
    public KernelRuntime start(String sessionId) {
        RuntimeLocation location = locations.locate(sessionId)
                .orElseThrow(() -> new IllegalStateException(
                        "找不到 Runtime 路径（会话不存在或归属已停用）: " + sessionId));
        AgentRuntimeConfig config = agentRuntimes.find(sessionId)
                .orElseThrow(() -> new IllegalStateException(
                        "找不到 Agent Runtime 配置: " + sessionId));
        try {
            workspaceFiles.provision(location);
            DshSessionPatch.write(location.patchFile(),
                    DshSessionPatch.render(location, config, providers.list()));
            // patch 由网关写入；DSH 以 Principal UID 运行，必须能读。
            Files.setPosixFilePermissions(
                    location.patchFile(), java.nio.file.attribute.PosixFilePermissions
                            .fromString("rw-r--r--"));
            return new DshKernelRuntime(
                    DshRuntime.start(settings, location, config, sessionId, launcher));
        } catch (IOException failure) {
            String message = failure.getMessage() != null
                    && failure.getMessage().contains("无法建立文件隔离")
                    ? failure.getMessage()
                    : "启动 DSH 失败: " + sessionId;
            throw new IllegalStateException(message, failure);
        }
    }
}
