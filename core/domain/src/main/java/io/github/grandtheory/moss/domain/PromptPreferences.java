package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 一个 Principal 的提示词偏好与默认层覆盖。
 *
 * <p>文本字段为 {@code null} 表示使用内置默认；构造时把空白文本归一为
 * {@code null}，避免“有覆盖但内容为空”的二义。所有文本上限 8000 字符。
 */
public record PromptPreferences(
        String tenantId,
        String principalId,
        ResponseStyle responseStyle,
        PromptLanguage language,
        FormattingStyle formatting,
        String instructions,
        String commonPrompt,
        String mainPrompt,
        String workerPrompt,
        String subagentPrompt,
        Instant updatedAt) {

    public static final int MAX_PROMPT_LENGTH = 8000;

    public PromptPreferences {
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requirePresent(responseStyle, "responseStyle");
        DomainChecks.requirePresent(language, "language");
        DomainChecks.requirePresent(formatting, "formatting");
        instructions = promptOrNull(instructions, "instructions");
        commonPrompt = promptOrNull(commonPrompt, "commonPrompt");
        mainPrompt = promptOrNull(mainPrompt, "mainPrompt");
        workerPrompt = promptOrNull(workerPrompt, "workerPrompt");
        subagentPrompt = promptOrNull(subagentPrompt, "subagentPrompt");
    }

    /** 没有保存过偏好时的默认值；不落库。 */
    public static PromptPreferences defaults(String tenantId, String principalId) {
        return new PromptPreferences(tenantId, principalId,
                ResponseStyle.CONCISE, PromptLanguage.FOLLOW, FormattingStyle.MINIMAL,
                null, null, null, null, null, null);
    }

    /** 空白 = 未设置；非空必须 ≤8000 个 UTF-16 字符。 */
    private static String promptOrNull(String value, String field) {
        if (value == null || value.isBlank()) {
            return null;
        }
        if (value.codePointCount(0, value.length()) > MAX_PROMPT_LENGTH) {
            throw new IllegalArgumentException(field + " 最多 " + MAX_PROMPT_LENGTH + " 字符");
        }
        return value;
    }
}
