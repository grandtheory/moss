package io.github.grandtheory.moss.application;

/** 确认方案稳定业务错误码。 */
public final class ConfirmationException extends RuntimeException {

    public static final String NOT_FOUND = "E_CONFIRMATION_NOT_FOUND";
    public static final String INVALID = "E_CONFIRMATION_INVALID";
    public static final String REQUIRED = "E_CONFIRMATION_REQUIRED";
    public static final String USED = "E_CONFIRMATION_USED";
    public static final String EXPIRED = "E_CONFIRMATION_EXPIRED";
    public static final String BUSY = "E_CONFIRMATION_BUSY";
    public static final String TOKEN_INVALID = "E_CONFIRMATION_TOKEN";
    public static final String NODE_FIXED = "E_CONFIRMATION_NODE_FIXED";
    public static final String ACCESS_DENIED = "E_ACCESS_DENIED";
    public static final String BRIEF_REQUIRED = "E_BRIEF_REQUIRED";
    public static final String BRIEF_TOO_LONG = "E_BRIEF_TOO_LONG";

    private final String code;
    private final String field;

    public ConfirmationException(String code, String message) {
        this(code, message, null);
    }

    public ConfirmationException(String code, String message, String field) {
        super(message);
        this.code = code;
        this.field = field;
    }

    public String code() {
        return code;
    }

    public String field() {
        return field;
    }
}
