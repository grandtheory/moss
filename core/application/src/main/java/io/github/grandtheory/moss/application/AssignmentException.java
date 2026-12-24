package io.github.grandtheory.moss.application;

/** Assignment 控制面的稳定业务错误；由 Control 映射到 HTTP 状态与错误码。 */
public final class AssignmentException extends RuntimeException {

    public static final String NOT_FOUND = "E_ASSIGNMENT_NOT_FOUND";
    public static final String CONFLICT = "E_ASSIGNMENT_CONFLICT";
    public static final String INVALID = "E_ASSIGNMENT_INVALID";
    public static final String SESSION_NOT_FOUND = "E_SESSION_NOT_FOUND";
    public static final String REPORT_SESSION_MISMATCH = "E_REPORT_SESSION_MISMATCH";
    public static final String DELIVERY_NOT_FOUND = "E_DELIVERY_NOT_FOUND";
    public static final String ACCESS_DENIED = "E_ACCESS_DENIED";
    public static final String NODE_MISMATCH = "E_ASSIGNMENT_NODE_MISMATCH";
    public static final String NODE_NOT_FOUND = "E_NODE_NOT_FOUND";
    public static final String NODE_UNAVAILABLE = "E_NODE_UNAVAILABLE";

    private final String code;

    public AssignmentException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }
}
