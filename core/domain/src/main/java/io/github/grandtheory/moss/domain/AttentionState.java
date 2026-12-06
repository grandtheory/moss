package io.github.grandtheory.moss.domain;

/** AttentionItem 的状态；只有 OPEN 会出现在待处理队列。 */
public enum AttentionState {
    OPEN,
    RESOLVED,
    EXPIRED,
    CANCELLED
}
