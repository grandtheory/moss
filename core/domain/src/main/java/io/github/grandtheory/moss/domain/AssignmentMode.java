package io.github.grandtheory.moss.domain;

/** 一笔 Assignment 的派发方式。 */
public enum AssignmentMode {
    CONTINUE("continue"),
    SPAWN("spawn");

    private final String dbValue;

    AssignmentMode(String dbValue) {
        this.dbValue = dbValue;
    }

    public String dbValue() {
        return dbValue;
    }

    public static AssignmentMode fromDb(String value) {
        for (AssignmentMode mode : values()) {
            if (mode.dbValue.equals(value)) {
                return mode;
            }
        }
        throw new IllegalArgumentException("未知 assignment mode: " + value);
    }
}
