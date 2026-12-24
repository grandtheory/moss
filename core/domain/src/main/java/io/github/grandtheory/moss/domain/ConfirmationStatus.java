package io.github.grandtheory.moss.domain;

/** 确认方案状态；CONFIRMED/CANCELLED/EXPIRED 为终态。 */
public enum ConfirmationStatus {
    PENDING,
    EXECUTING,
    CONFIRMED,
    CANCELLED,
    EXPIRED;

    public boolean terminal() {
        return this == CONFIRMED || this == CANCELLED || this == EXPIRED;
    }
}
