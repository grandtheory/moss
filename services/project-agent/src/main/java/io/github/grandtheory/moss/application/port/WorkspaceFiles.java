package io.github.grandtheory.moss.application.port;

import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;

/**
 * 按 Principal 的归属链 provision 文件系统边界。
 *
 * <p>实现必须幂等、fail-closed：无法建立权限边界时抛异常，调用方不得启动 Runtime。
 */
@FunctionalInterface
public interface WorkspaceFiles {

    void provision(RuntimeLocation location);
}
