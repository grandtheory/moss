package io.github.grandtheory.moss.application.toolguard;

/** 服务端工具目录的一项；插件上报的风险不参与决策。 */
public record ToolDefinition(
        String tool,
        ToolScope scope,
        ToolRisk risk,
        boolean requiresPath,
        boolean enabled) {

    public ToolDefinition {
        if (tool == null || tool.isBlank()) {
            throw new IllegalArgumentException("tool 不能为空");
        }
        if (scope == null || risk == null) {
            throw new IllegalArgumentException("scope/risk 不能为空");
        }
    }
}
