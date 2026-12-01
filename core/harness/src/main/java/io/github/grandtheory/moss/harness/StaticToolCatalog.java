package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import io.github.grandtheory.moss.application.toolguard.ToolCatalog;
import io.github.grandtheory.moss.application.toolguard.ToolDefinition;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.application.toolguard.ToolScope;

/** 构建期只读工具目录；生产使用 {@link #baseline()}，与 DSH 实际工具面对齐。 */
public final class StaticToolCatalog implements ToolCatalog {

    private final Map<String, ToolDefinition> tools;

    public StaticToolCatalog(List<ToolDefinition> tools) {
        Map<String, ToolDefinition> indexed = new LinkedHashMap<>();
        for (ToolDefinition tool : tools) {
            if (indexed.put(tool.tool(), tool) != null) {
                throw new IllegalArgumentException("工具目录重复: " + tool.tool());
            }
        }
        this.tools = Map.copyOf(indexed);
    }

    @Override
    public Optional<ToolDefinition> find(String tool) {
        return Optional.ofNullable(tools.get(tool));
    }

    List<ToolDefinition> definitions() {
        return List.copyOf(tools.values());
    }

    /**
     * 与当前 DSH profile 实际注册工具面对齐的基线目录。
     *
     * <p>来源与采集时间写在资源文件的 {@code source} 字段；DSH 升级新增工具时，
     * 测试会因快照差异失败，需要一次显式目录更新。
     */
    public static StaticToolCatalog baseline() {
        try (InputStream input = StaticToolCatalog.class.getResourceAsStream("/tool-catalog.json")) {
            if (input == null) {
                throw new IllegalStateException("缺少工具目录资源 /tool-catalog.json");
            }
            JsonNode root = JsonMapper.builder().build().readTree(input);
            JsonNode entries = root.get("tools");
            if (entries == null || !entries.isArray()) {
                throw new IllegalStateException("tool-catalog.json 缺少 tools 数组");
            }
            List<ToolDefinition> definitions = new ArrayList<>();
            for (JsonNode entry : entries) {
                for (String field : List.of("name", "scope", "risk", "requiresPath", "enabled")) {
                    if (!entry.hasNonNull(field)) {
                        throw new IllegalStateException("tool-catalog.json 条目缺少 " + field);
                    }
                }
                definitions.add(new ToolDefinition(
                        entry.get("name").asText(),
                        ToolScope.valueOf(entry.get("scope").asText()),
                        ToolRisk.valueOf(entry.get("risk").asText()),
                        entry.get("requiresPath").asBoolean(),
                        entry.get("enabled").asBoolean()));
            }
            return new StaticToolCatalog(definitions);
        } catch (IOException failure) {
            throw new IllegalStateException("读取工具目录失败", failure);
        }
    }

    /** C2a 测试用的最小工具面；生产装配使用 {@link #baseline()}。 */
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
