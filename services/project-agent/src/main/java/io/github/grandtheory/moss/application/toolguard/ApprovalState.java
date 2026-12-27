package io.github.grandtheory.moss.application.toolguard;

/** 审批状态机；只有 APPROVED 且未消费可以派发。 */
public enum ApprovalState {
    PENDING,
    APPROVED,
    DENIED,
    EXPIRED,
    CANCELLED
}
