package io.github.grandtheory.moss.portal.host;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/** Host 启动/停止接缝；生产实现是 DshHostLauncher，测试可替换。 */
public interface HostLauncher {

    HostRuntime launch(PrincipalContext identity, RuntimeLocation location, boolean guardEnabled);

    default void stop(HostRuntime runtime) {
        if (runtime != null) {
            runtime.close();
        }
    }
}
