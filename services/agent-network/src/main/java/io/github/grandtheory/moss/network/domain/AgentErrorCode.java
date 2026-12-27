package io.github.grandtheory.moss.network.domain;

public enum AgentErrorCode {
    NOT_FOUND("E_NOT_FOUND"),
    VALIDATION("E_VALIDATION"),
    UNSUPPORTED("E_UNSUPPORTED"),
    CONFLICT("E_CONFLICT"),
    UNAVAILABLE("E_UNAVAILABLE"),
    INTERNAL("E_INTERNAL"),
    UNKNOWN("E_UNKNOWN");

    private final String wire;

    AgentErrorCode(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }
}
