package io.github.grandtheory.moss.application.toolguard;

import java.util.Optional;

/** 服务端只读工具目录；未知工具由调用方 deny。 */
public interface ToolCatalog {

    Optional<ToolDefinition> find(String tool);
}
