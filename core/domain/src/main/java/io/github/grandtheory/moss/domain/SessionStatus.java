package io.github.grandtheory.moss.domain;

/** Session 状态；{@code ENDED} 之后不能再续跑。 */
public enum SessionStatus {
    ACTIVE,
    IDLE,
    ENDED
}
