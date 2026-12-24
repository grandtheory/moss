package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;

import io.github.grandtheory.moss.domain.ModelProvider;

/** Xiaomi 路由固定走 MiMo 的 Anthropic Messages 端点，而不是 OpenAI 兼容流。 */
class StaticModelProviderCatalogTest {

    @Test
    void xiaomiUsesAnthropicMessagesEndpoint() {
        ModelProvider xiaomi = xiaomi();

        assertThat(xiaomi.api()).isEqualTo("anthropic-messages");
        assertThat(xiaomi.baseUrl()).isEqualTo("https://api.xiaomimimo.com/anthropic");
        assertThat(xiaomi.apiKeyEnv()).isEqualTo("XIAOMI_API_KEY");
        assertThat(xiaomi.compatibility().allowUnsignedThinking()).isTrue();
        assertThat(xiaomi.models())
                .singleElement()
                .satisfies(model -> {
                    assertThat(model.modelId()).isEqualTo("mimo-v2.6-flash");
                    assertThat(model.displayName()).isEqualTo("MiMo V2.6 Flash");
                    assertThat(model.contextWindow()).isEqualTo(1_048_576);
                    assertThat(model.reasoningEfforts()).isEmpty();
                });
    }

    /**
     * portal / Web Host 只读安装后的 {@code cordis.patch.yml}，CLI / serve 读
     * {@link StaticModelProviderCatalog}；两份投影漂移时这里先失败。
     */
    @Test
    @SuppressWarnings("unchecked")
    void profileYamlMatchesCatalogRoute() {
        List<Map<String, Object>> rows = new Yaml().load(readRepoFile("web/src/cordis.patch.yml"));
        Map<String, Object> llm = rows.stream()
                .filter(row -> "llm-pi-ai".equals(row.get("id")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> config = (Map<String, Object>) llm.get("config");
        Map<String, Object> providers = (Map<String, Object>) config.get("providers");
        Map<String, Object> xiaomi = (Map<String, Object>) providers.get("xiaomi");

        ModelProvider catalog = xiaomi();
        assertThat(xiaomi)
                .containsEntry("api", catalog.api())
                .containsEntry("baseURL", catalog.baseUrl())
                .containsEntry("apiKeyEnv", catalog.apiKeyEnv())
                .containsEntry("displayName", catalog.displayName());
        assertThat((Map<String, Object>) xiaomi.get("compat"))
                .containsEntry("allowEmptySignature", true);
        List<Map<String, Object>> models = (List<Map<String, Object>>) xiaomi.get("models");
        assertThat(models)
                .singleElement()
                .satisfies(model -> {
                    assertThat(model.get("id")).isEqualTo(catalog.models().getFirst().modelId());
                    assertThat(model.get("name"))
                            .isEqualTo(catalog.models().getFirst().displayName());
                    assertThat(model.get("contextWindow"))
                            .isEqualTo(catalog.models().getFirst().contextWindow());
                    assertThat(model).doesNotContainKey("reasoningEfforts");
                });

        // v40：DeepSeek 投影与 Java 目录一致；自动路由不写进 llm-pi-ai。
        Map<String, Object> deepseek = (Map<String, Object>) providers.get("deepseek");
        ModelProvider deepseekCatalog = deepseek();
        assertThat(deepseek)
                .containsEntry("api", deepseekCatalog.api())
                .containsEntry("baseURL", deepseekCatalog.baseUrl())
                .containsEntry("apiKeyEnv", deepseekCatalog.apiKeyEnv())
                .containsEntry("displayName", deepseekCatalog.displayName());
        assertThat((Map<String, Object>) deepseek.get("compat"))
                .containsEntry("allowEmptySignature", true);
        List<Map<String, Object>> deepseekModels =
                (List<Map<String, Object>>) deepseek.get("models");
        assertThat(deepseekModels)
                .singleElement()
                .satisfies(model -> {
                    assertThat(model.get("id")).isEqualTo("deepseek-flash");
                    assertThat(model.get("name")).isEqualTo("DeepSeek V4.1 Flash");
                    assertThat(model.get("contextWindow")).isEqualTo(1_000_000);
                    assertThat(model).doesNotContainKey("reasoningEfforts");
                });
        assertThat(providers).doesNotContainKey("moss");

        Map<String, Object> defaultModel = rows.stream()
                .filter(row -> "agent-default-model".equals(row.get("id")))
                .findFirst()
                .orElseThrow();
        Map<String, Object> defaultConfig = (Map<String, Object>) defaultModel.get("config");
        assertThat(defaultConfig)
                .containsEntry("provider", "moss")
                .containsEntry("model", "auto");

        List<Map<String, Object>> insertRows = rows.stream()
                .filter(row -> row.containsKey("insert"))
                .toList();
        assertThat(insertRows)
                .extracting(row -> (List<Map<String, Object>>) row.get("insert"))
                .flatExtracting(list -> list)
                .anySatisfy(plugin -> {
                    assertThat(plugin)
                            .containsEntry("id", "moss-model-router")
                            .containsEntry("name", "./plugins/moss-model-router/index.mjs");
                });
    }

    @Test
    void deepseekUsesAnthropicMessagesEndpoint() {
        ModelProvider deepseek = deepseek();

        assertThat(deepseek.api()).isEqualTo("anthropic-messages");
        assertThat(deepseek.baseUrl()).isEqualTo("https://api.deepseek.com/anthropic");
        assertThat(deepseek.apiKeyEnv()).isEqualTo("DEEPSEEK_API_KEY");
        assertThat(deepseek.compatibility().allowUnsignedThinking()).isTrue();
        assertThat(deepseek.models())
                .singleElement()
                .satisfies(model -> {
                    assertThat(model.modelId()).isEqualTo("deepseek-flash");
                    assertThat(model.displayName()).isEqualTo("DeepSeek V4.1 Flash");
                    assertThat(model.contextWindow()).isEqualTo(1_000_000);
                    assertThat(model.reasoningEfforts()).isEmpty();
                });
    }

    @Test
    void autoProviderIsMarkedAsRouterRoute() {
        ModelProvider auto = StaticModelProviderCatalog.mossAuto("moss", "auto");

        assertThat(auto.providerId()).isEqualTo("moss");
        assertThat(auto.displayName()).isEqualTo("Moss");
        assertThat(auto.api()).isEqualTo(StaticModelProviderCatalog.AUTO_API);
        assertThat(auto.apiKeyEnv()).isNull();
        assertThat(auto.models())
                .singleElement()
                .satisfies(model -> {
                    assertThat(model.modelId()).isEqualTo("auto");
                    assertThat(model.displayName()).isEqualTo("自动");
                });
    }

    private static ModelProvider xiaomi() {
        return StaticModelProviderCatalog.xiaomi(
                "xiaomi", "mimo-v2.6-flash", "XIAOMI_API_KEY");
    }

    private static ModelProvider deepseek() {
        return StaticModelProviderCatalog.deepseek(
                "deepseek", "deepseek-flash", "DEEPSEEK_API_KEY");
    }

    /** Surefire 的 user.dir 是模块目录，从当前目录向上找仓库文件。 */
    private static String readRepoFile(String relative) {
        for (Path dir = Path.of("").toAbsolutePath(); dir != null; dir = dir.getParent()) {
            Path candidate = dir.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                try {
                    return Files.readString(candidate);
                } catch (IOException failure) {
                    throw new UncheckedIOException(failure);
                }
            }
        }
        throw new IllegalStateException("找不到仓库文件: " + relative);
    }
}
