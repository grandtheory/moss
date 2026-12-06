package io.github.grandtheory.moss.domain;

import java.util.Set;

/** Task 的生命周期；只允许白名单迁移。 */
public enum TaskStatus {
    INBOX,
    ACTIVE,
    WAITING,
    DONE,
    ARCHIVED;

    private static final Set<TaskStatus> FROM_INBOX = Set.of(ACTIVE, ARCHIVED);
    private static final Set<TaskStatus> FROM_ACTIVE = Set.of(WAITING, DONE, ARCHIVED);
    private static final Set<TaskStatus> FROM_WAITING = Set.of(ACTIVE, DONE, ARCHIVED);
    private static final Set<TaskStatus> FROM_DONE = Set.of(ARCHIVED);
    /** 归档可恢复：回到 INBOX，重新进入待办。 */
    private static final Set<TaskStatus> FROM_ARCHIVED = Set.of(INBOX);

    public boolean canTransitionTo(TaskStatus next) {
        return switch (this) {
            case INBOX -> FROM_INBOX.contains(next);
            case ACTIVE -> FROM_ACTIVE.contains(next);
            case WAITING -> FROM_WAITING.contains(next);
            case DONE -> FROM_DONE.contains(next);
            case ARCHIVED -> FROM_ARCHIVED.contains(next);
        };
    }
}
