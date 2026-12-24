package io.github.grandtheory.moss.adapter.dsh;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.domain.ModelProvider;

/** T14：自动路由的双 key 都进入脱敏列表，且 redact 不泄露任一值。 */
class DshRuntimeSecretTest {

    @Test
    void autoRouteRedactsBothModelKeys() {
        ModelProvider auto = new ModelProvider(
                "moss", "Moss", "moss-auto", "http://127.0.0.1/auto", null,
                List.of(new io.github.grandtheory.moss.domain.ProviderModel(
                        "auto", "自动", 1_000_000, List.of())));
        assertThat(DshRuntime.keyEnvNames(auto))
                .containsExactly("XIAOMI_API_KEY", "DEEPSEEK_API_KEY");

        String xiaomiKey = "xiaomi-secret-value-123";
        String deepseekKey = "deepseek-secret-value-456";
        List<String> secrets = DshRuntime.secretValues(
                Map.of(
                        "XIAOMI_API_KEY", xiaomiKey,
                        "DEEPSEEK_API_KEY", deepseekKey),
                List.of(), DshRuntime.keyEnvNames(auto));

        assertThat(secrets).contains(xiaomiKey, deepseekKey);
        assertThat(DshRuntime.redact(
                "failed xiaomi=" + xiaomiKey + " deepseek=" + deepseekKey, secrets))
                .isEqualTo("failed xiaomi=*** deepseek=***");
    }

    @Test
    void defaultCommandPrecheckSkipsAutoAndRejectsMissingSingleProviderKey() {
        DshSettings defaultCommand = new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "moss", "auto",
                java.nio.file.Path.of(System.getProperty("java.io.tmpdir")).toAbsolutePath(),
                null, java.time.Duration.ofSeconds(5), java.time.Duration.ofSeconds(2),
                List.of());
        ModelProvider auto = new ModelProvider(
                "moss", "Moss", "moss-auto", "http://127.0.0.1/auto", null,
                List.of(new io.github.grandtheory.moss.domain.ProviderModel(
                        "auto", "自动", 1_000_000, List.of())));
        ModelProvider xiaomi = new ModelProvider(
                "xiaomi", "Xiaomi MiMo", ModelProvider.ANTHROPIC_MESSAGES,
                "https://api.xiaomimimo.com/anthropic", "XIAOMI_API_KEY",
                List.of(new io.github.grandtheory.moss.domain.ProviderModel(
                        "mimo-v2.6-flash", "MiMo V2.6 Flash", 1_048_576, List.of())));

        assertThat(DshRuntime.keyEnvNames(auto))
                .containsExactly("XIAOMI_API_KEY", "DEEPSEEK_API_KEY");
        org.assertj.core.api.Assertions.assertThatCode(
                () -> DshRuntime.requireModelKey(defaultCommand, auto, Map.of()))
                .doesNotThrowAnyException();
        org.assertj.core.api.Assertions.assertThatThrownBy(
                () -> DshRuntime.requireModelKey(defaultCommand, xiaomi, Map.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("XIAOMI_API_KEY");
        org.assertj.core.api.Assertions.assertThatCode(
                () -> DshRuntime.requireModelKey(
                        defaultCommand, xiaomi, Map.of("XIAOMI_API_KEY", "value")))
                .doesNotThrowAnyException();
    }
}
