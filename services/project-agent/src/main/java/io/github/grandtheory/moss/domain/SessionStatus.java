package io.github.grandtheory.moss.domain;

/**
 * Session 生命周期状态。
 *
 * <p>{@code ACTIVE}/{@code IDLE} 表示已被 Host 采纳；{@code DORMANT} 表示 Host 回收/重启/停机后
 * 暂不在内存，但历史仍在、可被 {@code session_continue} 唤醒；{@code ENDED} 才是真正终态，
 * 之后不能再续跑。
 */
public enum SessionStatus {
    ACTIVE,
    IDLE,
    DORMANT,
    ENDED
}
