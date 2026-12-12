package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.PromptPreferencesDraft;
import io.github.grandtheory.moss.application.PromptPreferencesService;
import io.github.grandtheory.moss.domain.FormattingStyle;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.PromptLanguage;
import io.github.grandtheory.moss.domain.ResponseStyle;
import io.github.grandtheory.moss.harness.memory.InMemoryPromptPreferencesStore;
import io.github.grandtheory.moss.harness.support.FixedClock;

class PromptPreferencesServiceTest {

    private final InMemoryPromptPreferencesStore store = new InMemoryPromptPreferencesStore();
    private final PromptPreferencesService service = new PromptPreferencesService(
            store, new FixedClock(Instant.parse("2026-12-13T00:00:00Z")));

    private static Principal principal(String id) {
        return new Principal(id, "t_prefs", PrincipalKind.HUMAN, null,
                "Prefs", 32000, PrincipalStatus.ACTIVE);
    }

    @Test
    void returnsDefaultsUntilSaved() {
        var value = service.get(principal("p_a"));
        assertThat(value.responseStyle()).isEqualTo(ResponseStyle.CONCISE);
        assertThat(value.language()).isEqualTo(PromptLanguage.FOLLOW);
        assertThat(value.formatting()).isEqualTo(FormattingStyle.MINIMAL);
        assertThat(value.updatedAt()).isNull();
    }

    @Test
    void savesAndReadsTheFullSnapshot() {
        var saved = service.save(principal("p_a"), new PromptPreferencesDraft(
                ResponseStyle.DETAILED, PromptLanguage.EN, FormattingStyle.STANDARD,
                "自由文本", "公共", "主会话", "项目会话", "子代理"));
        assertThat(saved.updatedAt()).isNotNull();
        assertThat(saved.instructions()).isEqualTo("自由文本");

        var read = service.get(principal("p_a"));
        assertThat(read.responseStyle()).isEqualTo(ResponseStyle.DETAILED);
        assertThat(read.language()).isEqualTo(PromptLanguage.EN);
        assertThat(read.formatting()).isEqualTo(FormattingStyle.STANDARD);
        assertThat(read.commonPrompt()).isEqualTo("公共");
        assertThat(read.mainPrompt()).isEqualTo("主会话");
        assertThat(read.workerPrompt()).isEqualTo("项目会话");
        assertThat(read.subagentPrompt()).isEqualTo("子代理");
    }

    @Test
    void savesArePrincipalScopedAndUpserts() {
        service.save(principal("p_a"), new PromptPreferencesDraft(
                ResponseStyle.STANDARD, PromptLanguage.ZH, FormattingStyle.MINIMAL,
                null, null, null, null, null));
        service.save(principal("p_b"), new PromptPreferencesDraft(
                ResponseStyle.DETAILED, PromptLanguage.EN, FormattingStyle.STANDARD,
                null, null, null, null, null));

        assertThat(service.get(principal("p_a")).responseStyle()).isEqualTo(ResponseStyle.STANDARD);
        assertThat(service.get(principal("p_b")).responseStyle()).isEqualTo(ResponseStyle.DETAILED);

        service.save(principal("p_a"), new PromptPreferencesDraft(
                ResponseStyle.CONCISE, PromptLanguage.FOLLOW, FormattingStyle.MINIMAL,
                null, null, null, null, null));
        assertThat(service.get(principal("p_a")).responseStyle()).isEqualTo(ResponseStyle.CONCISE);
        assertThat(service.get(principal("p_b")).responseStyle()).isEqualTo(ResponseStyle.DETAILED);
    }
}
