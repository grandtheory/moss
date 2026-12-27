package io.github.grandtheory.moss.domain;

/** 读取时从 Assignment 事实派生的只读阶段；不落库。 */
public enum AssignmentStage {
    QUEUED,
    DISPATCHING,
    RUNNING,
    WAITING_INPUT,
    REPORTED,
    CANCELLED,
    UNKNOWN
}
