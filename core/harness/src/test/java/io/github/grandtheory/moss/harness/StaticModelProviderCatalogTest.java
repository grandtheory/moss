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
                .satisfies(model -> assertThat(model.modelId()).isEqualTo("mimo-v2.6-flash"));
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
                .containsEntry("apiKeyEnv", catalog.apiKeyEnv());
        assertThat((Map<String, Object>) xiaomi.get("compat"))
                .containsEntry("allowEmptySignature", true);
        List<Map<String, Object>> models = (List<Map<String, Object>>) xiaomi.get("models");
        assertThat(models)
                .singleElement()
                .satisfies(model -> assertThat(model.get("id"))
                        .isEqualTo(catalog.models().getFirst().modelId()));
    }

    private static ModelProvider xiaomi() {
        return StaticModelProviderCatalog.xiaomi(
                "xiaomi", "mimo-v2.6-flash", "XIAOMI_API_KEY");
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
