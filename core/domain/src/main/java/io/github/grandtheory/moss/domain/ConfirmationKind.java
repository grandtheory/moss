package io.github.grandtheory.moss.domain;

public enum ConfirmationKind {
    CREATE_PROJECT("create_project"),
    NEW_SESSION("new_session");

    private final String wire;

    ConfirmationKind(String wire) {
        this.wire = wire;
    }

    public String wire() {
        return wire;
    }

    public static ConfirmationKind fromWire(String value) {
        for (ConfirmationKind kind : values()) {
            if (kind.wire.equals(value)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("未知确认方案类型: " + value);
    }
}
