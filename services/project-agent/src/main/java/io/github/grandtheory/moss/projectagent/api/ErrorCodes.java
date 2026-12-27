package io.github.grandtheory.moss.projectagent.api;

/** 契约 §6 稳定错误码。 */
public final class ErrorCodes {

    public static final String VALIDATION = "E_VALIDATION";
    public static final String FORBIDDEN = "E_FORBIDDEN";
    public static final String UNSUPPORTED = "E_UNSUPPORTED";
    public static final String CONFLICT = "E_CONFLICT";
    public static final String PROJECT_NOT_FOUND = "E_PROJECT_NOT_FOUND";
    public static final String PROJECT_ARCHIVED = "E_PROJECT_ARCHIVED";
    public static final String SESSION_NOT_FOUND = "E_SESSION_NOT_FOUND";
    public static final String SESSION_ENDED = "E_SESSION_ENDED";
    public static final String SESSION_BUSY = "E_SESSION_BUSY";
    public static final String TODO_NOT_FOUND = "E_TODO_NOT_FOUND";
    public static final String TODO_NOT_OPEN = "E_TODO_NOT_OPEN";
    public static final String UNAVAILABLE = "E_UNAVAILABLE";
    public static final String TIMEOUT = "E_TIMEOUT";
    public static final String INTERNAL = "E_INTERNAL";

    private ErrorCodes() {
    }

    public static boolean defaultRetryable(String code) {
        return SESSION_BUSY.equals(code) || UNAVAILABLE.equals(code) || TIMEOUT.equals(code);
    }

    public static OperationException error(String code, String message) {
        return new OperationException(code, message, defaultRetryable(code));
    }
}
