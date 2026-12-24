package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.ProviderCompatibility;
import io.github.grandtheory.moss.domain.ProviderModel;

/** T1：Provider 目录、Agent 默认模型与 persona 都由配置渲染，不写死 Xiaomi。 */
class DshSessionPatchTest {

    private static final ModelProvider XIAOMI = new ModelProvider(
            "xiaomi", "Xiaomi MiMo", "anthropic-messages",
            "https://api.xiaomimimo.com/anthropic", "XIAOMI_API_KEY",
            List.of(new ProviderModel(
                    "mimo-v2.6-flash", "MiMo Flash", 1_048_576, List.of())),
            ProviderCompatibility.UNSIGNED_THINKING);

    private static final ModelProvider DEEPSEEK = new ModelProvider(
            "deepseek", "DeepSeek", "anthropic-messages",
            "https://api.deepseek.com/anthropic", "DEEPSEEK_API_KEY",
            List.of(new ProviderModel(
                    "deepseek-flash", "DeepSeek V4.1 Flash", 1_000_000, List.of())),
            ProviderCompatibility.UNSIGNED_THINKING);

    private static final ModelProvider AUTO = new ModelProvider(
            "moss", "Moss", DshSessionPatch.AUTO_API,
            "http://127.0.0.1/auto", null,
            List.of(new ProviderModel("auto", "自动", 1_000_000, List.of())));

    private static final ModelProvider TEST_PROVIDER = new ModelProvider(
            "test-provider", "测试 Provider", "openai-completions",
            "https://example.test/v1", "TEST_API_KEY",
            List.of(new ProviderModel(
                    "test-model", "Test Model", 8_192, List.of("low", "high"))));

    @Test
    void rendersProviderCatalogAndAgentDefaults() {
        AgentRuntimeConfig config = config(
                new ModelSelection("test-provider", "test-model", "high"),
                "强调事实", "少客套");

        String yaml = DshSessionPatch.render(
                location(), config, List.of(XIAOMI, TEST_PROVIDER));

        assertThat(yaml)
                .contains("- id: llm-pi-ai")
                .contains("\"xiaomi\":")
                .contains("\"test-provider\":")
                .contains("apiKeyEnv: \"XIAOMI_API_KEY\"")
                .contains("apiKeyEnv: \"TEST_API_KEY\"")
                .contains("compat:")
                .contains("allowEmptySignature: true")
                .contains("reasoningEfforts:")
                .contains("\"low\": \"low\"")
                .contains("\"high\": \"high\"");
        assertThat(yaml)
                .contains("- id: agent-default-model")
                .contains("provider: \"test-provider\"")
                .contains("model: \"test-model\"")
                .contains("reasoningEffort: \"high\"");
        assertThat(yaml)
                .contains("personaPrefix: \"强调事实\"")
                .contains("personaSuffix: \"少客套\"")
                .contains(location().sessionsRoot().toString());
        // Agent 只能追加 persona，不能关闭 Harness 身份或自带密钥/端点。
        assertThat(yaml).doesNotContain("includeHarnessIdentity", "complete:");
        assertThat(yaml).containsOnlyOnce("apiKeyEnv: \"XIAOMI_API_KEY\"")
                .containsOnlyOnce("apiKeyEnv: \"TEST_API_KEY\"");
    }

    @Test
    void omitsReasoningEffortWhenUnset() {
        AgentRuntimeConfig config = config(
                new ModelSelection("xiaomi", "mimo-v2.6-flash", null), "", "");

        String yaml = DshSessionPatch.render(location(), config, List.of(XIAOMI));

        assertThat(yaml).doesNotContain("reasoningEffort:");
    }

    @Test
    @SuppressWarnings("unchecked")
    void renderedPatchIsValidYaml() {
        AgentRuntimeConfig config = config(
                new ModelSelection("test-provider", "test-model", "high"),
                "强调事实", "少客套");

        String yaml = DshSessionPatch.render(
                location(), config, List.of(XIAOMI, TEST_PROVIDER));

        List<Map<String, Object>> rows = new Yaml().load(yaml);
        assertThat(rows).extracting(row -> row.get("id")).containsExactly(
                "session-persistence-jsonl",
                "storage-json",
                "llm-pi-ai",
                "agent-default-model",
                "system-prompt");

        Map<String, Object> llm = find(rows, "llm-pi-ai");
        Map<String, Object> llmConfig = (Map<String, Object>) llm.get("config");
        Map<String, Object> providers = (Map<String, Object>) llmConfig.get("providers");
        assertThat(providers).containsKeys("xiaomi", "test-provider");
        Map<String, Object> xiaomiProvider = (Map<String, Object>) providers.get("xiaomi");
        assertThat(xiaomiProvider)
                .containsEntry("api", "anthropic-messages")
                .containsEntry("baseURL", "https://api.xiaomimimo.com/anthropic");
        assertThat((Map<String, Object>) xiaomiProvider.get("compat"))
                .containsEntry("allowEmptySignature", true);
        Map<String, Object> testProvider = (Map<String, Object>) providers.get("test-provider");
        assertThat(testProvider.get("apiKeyEnv")).isEqualTo("TEST_API_KEY");
        assertThat(testProvider).doesNotContainKey("compat");

        Map<String, Object> defaults = find(rows, "agent-default-model");
        Map<String, Object> defaultConfig = (Map<String, Object>) defaults.get("config");
        assertThat(defaultConfig)
                .containsEntry("provider", "test-provider")
                .containsEntry("model", "test-model")
                .containsEntry("reasoningEffort", "high");

        Map<String, Object> prompt = find(rows, "system-prompt");
        Map<String, Object> promptConfig = (Map<String, Object>) prompt.get("config");
        assertThat(promptConfig)
                .containsEntry("personaPrefix", "强调事实")
                .containsEntry("personaSuffix", "少客套");
    }

    private static Map<String, Object> find(
            List<Map<String, Object>> rows, String id) {
        return rows.stream()
                .filter(row -> id.equals(row.get("id")))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing patch row: " + id));
    }

    @Test
    void rendersEmptySignatureForAnyAnthropicMessagesProviderThatDeclaresIt() {
        ModelProvider otherAnthropic = new ModelProvider(
                "other-anthropic", "Other Anthropic", "anthropic-messages",
                "https://api.other.test/anthropic", "OTHER_API_KEY",
                List.of(new ProviderModel(
                        "other-model", "Other Model", 131_072, List.of())),
                ProviderCompatibility.UNSIGNED_THINKING);
        ModelSelection selection = new ModelSelection(
                "other-anthropic", "other-model", null);
        AgentDefinition definition = new AgentDefinition(
                "t_default", "p_1", "main@p_1", selection, "", "");
        AgentRuntimeConfig config = new AgentRuntimeConfig(
                definition, selection, otherAnthropic);

        String yaml = DshSessionPatch.render(location(), config, List.of(otherAnthropic));

        assertThat(yaml).contains("allowEmptySignature: true");
    }

    @Test
    void keepsStrictThinkingForAnthropicProviderWithoutTheFlag() {
        ModelProvider strictAnthropic = new ModelProvider(
                "strict-anthropic", "Strict Anthropic", ModelProvider.ANTHROPIC_MESSAGES,
                "https://api.strict.test/anthropic", "STRICT_API_KEY",
                List.of(new ProviderModel(
                        "strict-model", "Strict Model", 131_072, List.of())),
                ProviderCompatibility.STRICT);
        ModelSelection selection = new ModelSelection(
                "strict-anthropic", "strict-model", null);
        AgentDefinition definition = new AgentDefinition(
                "t_default", "p_1", "main@p_1", selection, "", "");
        AgentRuntimeConfig config = new AgentRuntimeConfig(
                definition, selection, strictAnthropic);

        String yaml = DshSessionPatch.render(location(), config, List.of(strictAnthropic));

        assertThat(yaml).doesNotContain("allowEmptySignature");
    }

    @Test
    void rendersEmptySignatureOnlyForAnthropicMessagesProviders() {
        ModelProvider openaiCompatible = new ModelProvider(
                "openai-compatible", "OpenAI Compatible", "openai-completions",
                "https://example.test/v1", "TEST_API_KEY",
                List.of(new ProviderModel(
                        "test-model", "Test Model", 8_192, List.of())),
                ProviderCompatibility.UNSIGNED_THINKING);
        ModelSelection selection = new ModelSelection(
                "openai-compatible", "test-model", null);
        AgentDefinition definition = new AgentDefinition(
                "t_default", "p_1", "main@p_1", selection, "", "");
        AgentRuntimeConfig config = new AgentRuntimeConfig(
                definition, selection, openaiCompatible);

        String yaml = DshSessionPatch.render(location(), config, List.of(openaiCompatible));

        assertThat(yaml).doesNotContain("allowEmptySignature");
    }

    @Test
    @SuppressWarnings("unchecked")
    void insertsToolGuardPluginRowWhenConfigured() {
        Path plugin = Path.of("/tmp/moss-test/plugins/moss-tool-guard.mjs");
        AgentRuntimeConfig config = config(
                new ModelSelection("xiaomi", "mimo-v2.6-flash", null), "", "");

        String yaml = DshSessionPatch.render(
                location(), config, List.of(XIAOMI), plugin);

        List<Map<String, Object>> rows = new Yaml().load(yaml);
        Map<String, Object> insert = rows.stream()
                .filter(row -> row.containsKey("insert"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("missing insert row"));
        List<Map<String, Object>> inserted = (List<Map<String, Object>>) insert.get("insert");
        assertThat(inserted).hasSize(1);
        assertThat(inserted.get(0))
                .containsEntry("id", "moss-tool-guard")
                .containsEntry("name", plugin.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void rendersDeepSeekAndSkipsAutoProviderInPiAi() {
        ModelSelection selection = new ModelSelection("moss", "auto", null);
        AgentDefinition definition = new AgentDefinition(
                "t_default", "p_1", "main@p_1", selection, "", "");
        AgentRuntimeConfig config = new AgentRuntimeConfig(definition, selection, AUTO);

        String yaml = DshSessionPatch.render(
                location(), config, List.of(XIAOMI, DEEPSEEK, AUTO));

        List<Map<String, Object>> rows = new Yaml().load(yaml);
        Map<String, Object> llm = rows.stream()
                .filter(row -> "llm-pi-ai".equals(row.get("id")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> providers = (Map<String, Object>)
                ((Map<String, Object>) llm.get("config")).get("providers");
        assertThat(providers).containsOnlyKeys("xiaomi", "deepseek");
        Map<String, Object> deepseek = (Map<String, Object>) providers.get("deepseek");
        assertThat(deepseek)
                .containsEntry("api", "anthropic-messages")
                .containsEntry("baseURL", "https://api.deepseek.com/anthropic")
                .containsEntry("apiKeyEnv", "DEEPSEEK_API_KEY");
        assertThat(yaml)
                .contains("provider: \"moss\"")
                .contains("model: \"auto\"")
                .doesNotContain("127.0.0.1/auto");
    }

    @Test
    @SuppressWarnings("unchecked")
    void insertsModelRouterPluginRowAlongsideToolGuard() {
        Path router = Path.of("/tmp/moss-test/plugins/moss-model-router.mjs");
        Path guard = Path.of("/tmp/moss-test/plugins/moss-tool-guard.mjs");
        AgentRuntimeConfig config = config(
                new ModelSelection("xiaomi", "mimo-v2.6-flash", null), "", "");

        String yaml = DshSessionPatch.render(
                location(), config, List.of(XIAOMI), guard, router);

        List<Map<String, Object>> rows = new Yaml().load(yaml);
        Map<String, Object> insert = rows.stream()
                .filter(row -> row.containsKey("insert"))
                .findFirst()
                .orElseThrow();
        List<Map<String, Object>> inserted =
                (List<Map<String, Object>>) insert.get("insert");
        assertThat(inserted)
                .extracting(row -> row.get("id"))
                .containsExactly("moss-model-router", "moss-tool-guard");
        assertThat(inserted.get(0)).containsEntry("name", router.toString());
        assertThat(inserted.get(1)).containsEntry("name", guard.toString());
    }

    @Test
    void omitsToolGuardPluginRowWhenAbsent() {
        AgentRuntimeConfig config = config(
                new ModelSelection("xiaomi", "mimo-v2.6-flash", null), "", "");

        String yaml = DshSessionPatch.render(location(), config, List.of(XIAOMI));

        assertThat(yaml).doesNotContain("moss-tool-guard");
    }

    @Test
    void quotesControlCharactersAndBackslashes() {
        assertThat(DshSessionPatch.quote("a\"b\\c\nd\te\rf"))
                .isEqualTo("\"a\\\"b\\\\c\\nd\\te\\rf\"");
        assertThat(DshSessionPatch.quote("x\u0001y")).isEqualTo("\"x\\u0001y\"");
        assertThat(DshSessionPatch.quote("a\u2028b\u2029c"))
                .isEqualTo("\"a\\u2028b\\u2029c\"");
    }

    private static AgentRuntimeConfig config(
            ModelSelection selection, String prefix, String suffix) {
        AgentDefinition definition = new AgentDefinition(
                "t_default", "p_1", "main@p_1", selection, prefix, suffix);
        ModelProvider provider = selection.providerId().equals(TEST_PROVIDER.providerId())
                ? TEST_PROVIDER
                : XIAOMI;
        return new AgentRuntimeConfig(definition, selection, provider);
    }

    private static RuntimeLocation location() {
        Path root = Path.of("/tmp/moss-test/tenants/t_default/principals/p_1");
        return new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"),
                root.resolve("sessions"),
                root.resolve("tmp"),
                root.resolve("home"),
                root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }
}
