package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Set;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.toolguard.ToolDefinition;
import io.github.grandtheory.moss.application.toolguard.ToolScope;

/** T4：目录与当前 DSH `moss-poc` 实际注册的工具面对齐。 */
class ToolCatalogBaselineTest {

    private static final List<String> REGISTERED = List.of(
            "ask_user_question", "bash", "create_goal", "edit", "exit_plan_mode",
            "get_goal", "glob", "grep", "job_kill", "job_list", "job_output",
            "list_agents", "document_convert", "document_recalculate", "document_render",
            "office_convert", "office_recalculate", "office_render",
            "plugin_manager", "present", "read", "read_image", "schedule_create",
            "schedule_edit", "schedule_list", "schedule_view", "send_message", "skill",
            "subagent", "subagent_fork", "team_task_create", "team_task_get",
            "team_task_list", "team_task_update", "todo_write", "update_goal",
            "visualize", "wait_agent", "web_fetch", "web_search", "workflow", "write");

    /** 真实模型请求 `request/header` 中出现过的工具（web_search 随 provider 变化）。 */
    /** v14 的 Moss 工作台工具；不属于 DSH 工具面，但必须出现在目录里。 */
    private static final List<String> MOSS_TOOLS = List.of(
            "task_create", "task_update", "session_spawn", "node_list", "task_list", "task_get",
            "session_overview", "session_detail", "session_dispatch",
            "session_continue", "session_stop",
            "result_submit", "attention_list", "attention_answer", "attention_decide",
            "subagent_spawn", "subagent_list", "subagent_message", "subagent_stop");

    private static final List<String> MODEL_VISIBLE = List.of(
            "ask_user_question", "bash", "create_goal", "edit", "get_goal", "glob",
            "grep", "job_kill", "job_list", "job_output", "list_agents",
            "plugin_manager", "present", "read", "read_image", "schedule_create",
            "schedule_edit", "schedule_list", "schedule_view", "send_message", "skill",
            "subagent", "subagent_fork", "todo_write", "update_goal", "visualize", "wait_agent",
            "web_fetch", "web_search", "workflow", "write",
            "session_overview", "session_detail", "session_dispatch",
            "session_continue", "session_stop",
            "node_list",
            "attention_answer", "attention_decide",
            "subagent_spawn", "subagent_list", "subagent_message", "subagent_stop");

    @Test
    void baselineCoversRegisteredAndModelVisibleTools() {
        StaticToolCatalog catalog = StaticToolCatalog.baseline();

        assertThat(catalog.definitions()).hasSize(61);
        assertThat(catalog.definitions())
                .extracting(ToolDefinition::tool)
                .containsExactlyInAnyOrderElementsOf(
                        java.util.stream.Stream.concat(
                                REGISTERED.stream(), MOSS_TOOLS.stream()).toList());
        assertThat(MODEL_VISIBLE).allSatisfy(tool -> assertThat(catalog.find(tool)).isPresent());
    }

    @Test
    void everyEntryIsSelfAndHasAConcreteRisk() {
        assertThat(StaticToolCatalog.baseline().definitions()).allSatisfy(tool -> {
            assertThat(tool.scope()).isEqualTo(ToolScope.SELF);
            assertThat(tool.risk()).isNotNull();
        });
    }

    /** v14 禁用原始委派：Worker 只能由 session_spawn 创建。 */
    @Test
    void disablesRawDelegationAndKeepsTaskToolsEnabled() {
        StaticToolCatalog catalog = StaticToolCatalog.baseline();
        assertThat(catalog.find("subagent")).get().satisfies(tool -> assertThat(tool.enabled()).isFalse());
        assertThat(catalog.find("subagent_fork")).get()
                .satisfies(tool -> assertThat(tool.enabled()).isFalse());
        assertThat(MOSS_TOOLS).allSatisfy(tool -> assertThat(catalog.find(tool)).get()
                .satisfies(definition -> assertThat(definition.enabled()).isTrue()));
        assertThat(catalog.definitions())
                .filteredOn(tool -> !"subagent".equals(tool.tool())
                        && !"subagent_fork".equals(tool.tool()))
                .allSatisfy(tool -> assertThat(tool.enabled()).isTrue());
    }

    @Test
    void pathFlagsMatchTheToolSurface() {
        StaticToolCatalog catalog = StaticToolCatalog.baseline();
        Set<String> withPath = Set.of(
                "edit", "document_convert", "document_recalculate", "document_render",
                "office_convert", "office_recalculate", "office_render",
                "read", "read_image", "write");
        assertThat(catalog.definitions())
                .filteredOn(tool -> withPath.contains(tool.tool()))
                .allSatisfy(tool -> assertThat(tool.requiresPath()).isTrue());
        assertThat(catalog.definitions())
                .filteredOn(tool -> !withPath.contains(tool.tool()))
                .allSatisfy(tool -> assertThat(tool.requiresPath()).isFalse());
    }
}
