package io.github.grandtheory.moss.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

class TaskTest {

    private static final Instant NOW = Instant.parse("2026-12-13T00:00:00Z");

    private static Task task(String title, String description, String instructions) {
        return new Task("t_1", "t_tenant", "p_1", "ws_1", title,
                description, instructions, "tasks/t_1", NOW, NOW, null);
    }

    @Test
    void titleIsRequiredButDescriptionAndInstructionsAreOptional() {
        assertThat(task("项目", null, null).description()).isNull();
        assertThat(task("项目", null, null).instructions()).isNull();
        assertThatThrownBy(() -> task("   ", null, null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void promptTextsAcceptEightThousandCharactersAndRejectMore() {
        String max = "x".repeat(PromptPreferences.MAX_PROMPT_LENGTH);
        assertThat(task("项目", max, max).description()).hasSize(8000);
        assertThatThrownBy(() -> task("项目", max + "x", null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> task("项目", null, max + "x"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void lengthIsCountedInUnicodeCharactersRatherThanUtf16Units() {
        String emoji = "😀".repeat(PromptPreferences.MAX_PROMPT_LENGTH);
        assertThat(emoji.length()).isEqualTo(PromptPreferences.MAX_PROMPT_LENGTH * 2);
        assertThat(task("项目", emoji, null).description()).isEqualTo(emoji);
        assertThatThrownBy(() -> task("项目", emoji + "😀", null))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
