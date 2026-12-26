package io.github.grandtheory.moss.network.service.domain;

public enum NetworkErrorCode {
    NOT_FOUND("E_NOT_FOUND"),
    VALIDATION("E_VALIDATION"),
    UNSUPPORTED("E_UNSUPPORTED"),
    CONFLICT("E_CONFLICT"),
    UNAUTHORIZED("E_UNAUTHORIZED"),
    UNAVAILABLE("E_UNAVAILABLE"),
    UNKNOWN("E_UNKNOWN"),
    INTERNAL("E_INTERNAL");

    private final String wire;

    NetworkErrorCode(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }
}
