package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;

/** A8：连接串不得带凭据，toString 不得泄露密码。 */
class PostgresSettingsTest {

    @Test
    void rejectsCredentialsInUrl() {
        assertThatThrownBy(() -> new PostgresSettings(
                "jdbc:postgresql://user:secret@localhost:5432/moss", "moss", "moss", 4))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能携带凭据");

        assertThatThrownBy(() -> new PostgresSettings(
                "jdbc:postgresql://localhost:5432/moss?password=secret", "moss", "moss", 4))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不能携带凭据");
    }

    @Test
    void masksPasswordInToString() {
        PostgresSettings settings = new PostgresSettings(
                "jdbc:postgresql://localhost:5432/moss", "moss", "secret", 4);

        assertThat(settings.toString())
                .contains("password=***")
                .doesNotContain("secret");
    }
}
