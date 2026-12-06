package io.github.grandtheory.moss.domain;

/** 需要用户决定的事项类型；动作本身说明类型，不在 UI 里再分 tab。 */
public enum AttentionKind {
    APPROVAL,
    CLARIFICATION,
    REVIEW,
    BLOCKED
}
