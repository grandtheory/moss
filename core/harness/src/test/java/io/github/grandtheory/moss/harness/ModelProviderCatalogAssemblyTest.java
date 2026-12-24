package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.ModelProvider;

/** 内置 Provider 目录：xiaomi、deepseek 与 moss/auto；默认命令拒绝未知 provider。 */
class ModelProviderCatalogAssemblyTest {

    @TempDir
    Path tempDir;

    @Test
    void alwaysExposesThreeBuiltinProvidersAndDefaultIsAuto() {
        ModelProviderCatalog catalog = MossAssembly.providerCatalog(settings("moss", "auto", "XIAOMI_API_KEY", List.of()));

        assertThat(catalog.list())
                .extracting(ModelProvider::providerId)
                .containsExactly("xiaomi", "deepseek", "moss");
        assertThat(catalog.find("xiaomi")).get()
                .satisfies(provider -> {
                    assertThat(provider.displayName()).isEqualTo("Xiaomi MiMo");
                    assertThat(provider.apiKeyEnv()).isEqualTo("XIAOMI_API_KEY");
                    assertThat(provider.models().getFirst().modelId()).isEqualTo("mimo-v2.6-flash");
                    assertThat(provider.models().getFirst().displayName())
                            .isEqualTo("MiMo V2.6 Flash");
                    assertThat(provider.models().getFirst().contextWindow()).isEqualTo(1_048_576);
                });
        assertThat(catalog.find("deepseek")).get()
                .satisfies(provider -> {
                    assertThat(provider.baseUrl()).isEqualTo("https://api.deepseek.com/anthropic");
                    assertThat(provider.apiKeyEnv()).isEqualTo("DEEPSEEK_API_KEY");
                    assertThat(provider.models().getFirst().modelId()).isEqualTo("deepseek-flash");
                });
        assertThat(catalog.find("moss")).get()
                .satisfies(provider -> {
                    assertThat(provider.api()).isEqualTo(StaticModelProviderCatalog.AUTO_API);
                    assertThat(provider.api()).isEqualTo("moss-auto");
                    assertThat(provider.models().getFirst().modelId()).isEqualTo("auto");
                });
    }

    @Test
    void mossProviderRejectsNonAutoModel() {
        assertThatThrownBy(() -> MossAssembly.providerCatalog(
                settings("moss", "mimo-v2.6-flash", "XIAOMI_API_KEY", List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--model=auto");
    }

    @Test
    void explicitXiaomiOrDeepSeekKeepsItsModelAndKeyWhileOthersStayBuiltin() {
        ModelProviderCatalog xiaomi = MossAssembly.providerCatalog(
                settings("xiaomi", "mimo-v2.6-flash", "CUSTOM_XIAOMI_KEY", List.of()));
        assertThat(xiaomi.find("xiaomi")).get()
                .satisfies(provider -> assertThat(provider.apiKeyEnv()).isEqualTo("CUSTOM_XIAOMI_KEY"));
        assertThat(xiaomi.find("deepseek")).get()
                .satisfies(provider -> assertThat(provider.apiKeyEnv()).isEqualTo("DEEPSEEK_API_KEY"));

        ModelProviderCatalog deepseek = MossAssembly.providerCatalog(
                settings("deepseek", "deepseek-flash", "DEEPSEEK_API_KEY", List.of()));
        assertThat(deepseek.find("xiaomi")).get()
                .satisfies(provider -> assertThat(provider.apiKeyEnv()).isEqualTo("XIAOMI_API_KEY"));
        assertThat(deepseek.find("deepseek")).get()
                .satisfies(provider -> assertThat(provider.apiKeyEnv()).isEqualTo("DEEPSEEK_API_KEY"));
        assertThat(deepseek.find("moss")).isPresent();
    }

    @Test
    void unknownProviderFailsForDefaultCommandButCustomCommandKeepsLegacySingleRoute() {
        assertThatThrownBy(() -> MossAssembly.providerCatalog(
                settings("other", "model", null, List.of())))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("只内置 xiaomi");

        ModelProviderCatalog custom = MossAssembly.providerCatalog(
                settings("other", "model", null, List.of("fake-dsh")));
        assertThat(custom.list())
                .singleElement()
                .satisfies(provider -> assertThat(provider.providerId()).isEqualTo("other"));
    }

    private DshSettings settings(String provider, String model, String keyEnv, List<String> command) {
        return new DshSettings(
                "0.2.3-alpha.3", "moss-poc", provider, model,
                tempDir.resolve("dsh-base").toAbsolutePath(), keyEnv,
                Duration.ofSeconds(5), Duration.ofSeconds(2), command);
    }
}
