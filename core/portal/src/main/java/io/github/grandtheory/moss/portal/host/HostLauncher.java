package io.github.grandtheory.moss.portal.host;

import java.nio.file.Path;

import io.github.grandtheory.moss.application.PrincipalContext;

/** Host 启动/停止接缝；生产实现是 DshHostLauncher，测试可替换。 */
public interface HostLauncher {

    HostRuntime launch(PrincipalContext identity, Path workspaceRoot, boolean guardEnabled);

    default void stop(HostRuntime runtime) {
        if (runtime != null) {
            runtime.close();
        }
    }
}
