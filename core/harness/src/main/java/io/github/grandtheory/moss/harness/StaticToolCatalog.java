package io.github.grandtheory.moss.harness;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.grandtheory.moss.application.toolguard.ToolCatalog;
import io.github.grandtheory.moss.application.toolguard.ToolDefinition;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.application.toolguard.ToolScope;

/** 构建期只读工具目录；C2b 再与 DSH profile 的实际工具面对齐。 */
public final class StaticToolCatalog implements ToolCatalog {

    private final Map<String, ToolDefinition> tools;

    public StaticToolCatalog(List<ToolDefinition> tools) {
        Map<String, ToolDefinition> indexed = new LinkedHashMap<>();
        for (ToolDefinition tool : tools) {
            indexed.put(tool.tool(), tool);
        }
        this.tools = Map.copyOf(indexed);
    }

    @Override
    public Optional<ToolDefinition> find(String tool) {
        return Optional.ofNullable(tools.get(tool));
    }

    /** C2a 的最小工具面；未列出的工具一律 deny。 */
    public static StaticToolCatalog defaults() {
        return new StaticToolCatalog(List.of(
                new ToolDefinition("read", ToolScope.SELF, ToolRisk.READ, true, true),
                new ToolDefinition("write", ToolScope.SELF, ToolRisk.WRITE, true, true),
                new ToolDefinition("edit", ToolScope.SELF, ToolRisk.WRITE, true, true),
                new ToolDefinition("bash", ToolScope.SELF, ToolRisk.IRREVERSIBLE, false, true),
                new ToolDefinition("subagent", ToolScope.SELF, ToolRisk.INTERNAL, false, true),
                new ToolDefinition("workflow", ToolScope.SELF, ToolRisk.INTERNAL, false, true),
                new ToolDefinition("cross.session.read", ToolScope.CROSS_PRINCIPAL,
                        ToolRisk.INTERNAL, false, true),
                new ToolDefinition("external.mail", ToolScope.EXTERNAL,
                        ToolRisk.EXTERNAL, false, true)));
    }
}
