package io.github.grandtheory.moss.network.service.domain;

public enum CommandStatus {
    ACCEPTED,
    ROUTED,
    ACKED,
    SUCCEEDED,
    FAILED,
    UNKNOWN;

    public boolean terminal() {
        return this == SUCCEEDED || this == FAILED || this == UNKNOWN;
    }
}
