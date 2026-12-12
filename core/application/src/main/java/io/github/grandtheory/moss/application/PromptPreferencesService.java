package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.PromptPreferencesStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PromptPreferences;

/** 读取与保存 Principal 的提示词偏好；无行时合成默认值，不写空行。 */
public final class PromptPreferencesService {

    private final PromptPreferencesStore store;
    private final Clock clock;

    public PromptPreferencesService(PromptPreferencesStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public PromptPreferences get(Principal principal) {
        return store.find(principal.tenantId(), principal.principalId())
                .orElseGet(() -> PromptPreferences.defaults(
                        principal.tenantId(), principal.principalId()));
    }

    public PromptPreferences save(Principal principal, PromptPreferencesDraft draft) {
        PromptPreferences preferences = new PromptPreferences(
                principal.tenantId(), principal.principalId(),
                draft.responseStyle(), draft.language(), draft.formatting(),
                draft.instructions(), draft.commonPrompt(), draft.mainPrompt(),
                draft.workerPrompt(), draft.subagentPrompt(), clock.now());
        store.save(preferences);
        return preferences;
    }
}
