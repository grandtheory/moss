package io.github.grandtheory.moss.projectagent.api;

import java.util.LinkedHashMap;
import java.util.Map;

/** 业务失败：稳定错误码 + 可重试标志 + 可公开 details。 */
public final class OperationException extends RuntimeException {

    private static final int MESSAGE_MAX_CODE_POINTS = 1000;

    private final String code;
    private final boolean retryable;
    private final Map<String, Object> details;

    public OperationException(String code, String message, boolean retryable,
                              Map<String, Object> details) {
        super(truncate(message == null || message.isBlank() ? code : message));
        this.code = code;
        this.retryable = retryable;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public OperationException(String code, String message, boolean retryable) {
        this(code, message, retryable, Map.of());
    }

    public String code() {
        return code;
    }

    public boolean retryable() {
        return retryable;
    }

    public Map<String, Object> details() {
        return details;
    }

    private static String truncate(String message) {
        if (message.codePointCount(0, message.length()) <= MESSAGE_MAX_CODE_POINTS) {
            return message;
        }
        return message.substring(0, message.offsetByCodePoints(0, MESSAGE_MAX_CODE_POINTS));
    }

    public Map<String, Object> errorMap() {
        LinkedHashMap<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", getMessage());
        error.put("retryable", retryable);
        if (!details.isEmpty()) {
            error.put("details", details);
        }
        return error;
    }
}
