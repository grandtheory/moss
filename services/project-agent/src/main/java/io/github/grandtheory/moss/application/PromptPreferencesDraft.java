package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.domain.FormattingStyle;
import io.github.grandtheory.moss.domain.PromptLanguage;
import io.github.grandtheory.moss.domain.ResponseStyle;

/** 一次偏好保存的完整输入；缺省文本在领域层归一为“使用内置默认”。 */
public record PromptPreferencesDraft(
        ResponseStyle responseStyle,
        PromptLanguage language,
        FormattingStyle formatting,
        String instructions,
        String commonPrompt,
        String mainPrompt,
        String workerPrompt,
        String subagentPrompt) {
}
