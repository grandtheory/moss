package io.github.grandtheory.moss.domain;

/** Worker 回执的语义；ready/blocked/failed/dropped 为终态。 */
public enum AssignmentReportKind {
    PROGRESS("progress", false),
    WAITING("waiting", false),
    READY("ready", true),
    BLOCKED("blocked", true),
    FAILED("failed", true),
    DROPPED("dropped", true);

    private final String dbValue;
    private final boolean terminal;

    AssignmentReportKind(String dbValue, boolean terminal) {
        this.dbValue = dbValue;
        this.terminal = terminal;
    }

    public String dbValue() {
        return dbValue;
    }

    public boolean terminal() {
        return terminal;
    }

    public static AssignmentReportKind fromDb(String value) {
        for (AssignmentReportKind kind : values()) {
            if (kind.dbValue.equals(value)) {
                return kind;
            }
        }
        throw new IllegalArgumentException("未知 assignment report kind: " + value);
    }
}
