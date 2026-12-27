package io.github.grandtheory.moss.portal.localagent;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 本地 Agent BFF 的业务/传输错误；消息不得包含凭据或远端内部细节。 */
public final class LocalAgentException extends RuntimeException {

    private final LocalAgentErrorCode code;
    private final boolean retryable;
    private final Map<String, Object> extra;

    public LocalAgentException(LocalAgentErrorCode code, String message) {
        this(code, message, code.retryable(), Map.of());
    }

    public LocalAgentException(LocalAgentErrorCode code, String message, boolean retryable) {
        this(code, message, retryable, Map.of());
    }

    public LocalAgentException(LocalAgentErrorCode code, String message,
                               boolean retryable, Map<String, Object> extra) {
        super(message);
        this.code = code;
        this.retryable = retryable;
        this.extra = extra == null || extra.isEmpty()
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(extra));
    }

    public LocalAgentErrorCode code() {
        return code;
    }

    public boolean isRetryable() {
        return retryable;
    }

    public Map<String, Object> extra() {
        return extra;
    }

    public static LocalAgentException disabled() {
        return new LocalAgentException(LocalAgentErrorCode.DISABLED, "本地 Agent 功能未启用");
    }

    public static LocalAgentException unavailable(String message) {
        return new LocalAgentException(LocalAgentErrorCode.UNAVAILABLE, message, true);
    }

    public static LocalAgentException forbidden() {
        return new LocalAgentException(LocalAgentErrorCode.FORBIDDEN,
                "这个本地 Agent 不可用或不属于当前账号。");
    }

    public static LocalAgentException notFound() {
        return new LocalAgentException(LocalAgentErrorCode.NOT_FOUND, "资源不存在");
    }

    public static LocalAgentException validation(String message) {
        return new LocalAgentException(LocalAgentErrorCode.VALIDATION, message);
    }
}
