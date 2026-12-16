package io.github.grandtheory.moss.domain;

/** 读模型里的会话状态分桶；由 SessionStateProjector 派生。 */
public enum SessionState {
    RUNNING,
    NEEDS,
    WAITING_INPUT,
    COMPLETED_UNREAD,
    IDLE,
    DORMANT,
    ENDED
}
