package io.github.grandtheory.moss.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class PromptPreferencesTest {

    @Test
    void defaultsUseTheDocumentedValues() {
        PromptPreferences value = PromptPreferences.defaults("t_1", "p_1");
        assertThat(value.responseStyle()).isEqualTo(ResponseStyle.CONCISE);
        assertThat(value.language()).isEqualTo(PromptLanguage.FOLLOW);
        assertThat(value.formatting()).isEqualTo(FormattingStyle.MINIMAL);
        assertThat(value.instructions()).isNull();
        assertThat(value.commonPrompt()).isNull();
        assertThat(value.updatedAt()).isNull();
    }

    @Test
    void blankTextMeansUnset() {
        PromptPreferences value = new PromptPreferences("t_1", "p_1",
                ResponseStyle.STANDARD, PromptLanguage.ZH, FormattingStyle.STANDARD,
                "   ", "\n", null, "", null, Instant.now());
        assertThat(value.instructions()).isNull();
        assertThat(value.commonPrompt()).isNull();
        assertThat(value.mainPrompt()).isNull();
        assertThat(value.workerPrompt()).isNull();
    }

    @Test
    void acceptsEightThousandCharactersAndRejectsMore() {
        String max = "x".repeat(PromptPreferences.MAX_PROMPT_LENGTH);
        PromptPreferences value = new PromptPreferences("t_1", "p_1",
                ResponseStyle.CONCISE, PromptLanguage.FOLLOW, FormattingStyle.MINIMAL,
                max, null, null, null, null, Instant.now());
        assertThat(value.instructions()).hasSize(8000);

        assertThatThrownBy(() -> new PromptPreferences("t_1", "p_1",
                ResponseStyle.CONCISE, PromptLanguage.FOLLOW, FormattingStyle.MINIMAL,
                max + "x", null, null, null, null, Instant.now()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("8000");
    }

    @Test
    void rejectsMissingIdentityAndEnums() {
        assertThatThrownBy(() -> new PromptPreferences(null, "p_1",
                ResponseStyle.CONCISE, PromptLanguage.FOLLOW, FormattingStyle.MINIMAL,
                null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new PromptPreferences("t_1", "p_1",
                null, PromptLanguage.FOLLOW, FormattingStyle.MINIMAL,
                null, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
