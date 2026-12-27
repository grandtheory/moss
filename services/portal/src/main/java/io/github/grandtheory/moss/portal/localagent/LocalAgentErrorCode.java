package io.github.grandtheory.moss.portal.localagent;

/** 本地 Agent BFF 的稳定错误码与 HTTP 状态映射。 */
public enum LocalAgentErrorCode {
    DISABLED("E_LOCAL_AGENT_DISABLED", 503, false),
    UNAVAILABLE("E_LOCAL_AGENT_UNAVAILABLE", 503, true),
    OFFLINE("E_LOCAL_AGENT_OFFLINE", 503, true),
    FORBIDDEN("E_LOCAL_AGENT_FORBIDDEN", 403, false),
    WRITE_FORBIDDEN("E_LOCAL_AGENT_WRITE_FORBIDDEN", 403, false),
    NOT_FOUND("E_LOCAL_AGENT_NOT_FOUND", 404, false),
    METHOD_NOT_ALLOWED("E_LOCAL_AGENT_METHOD_NOT_ALLOWED", 405, false),
    VALIDATION("E_LOCAL_AGENT_VALIDATION", 400, false),
    ERROR("E_LOCAL_AGENT_ERROR", 502, false),
    PROTOCOL("E_LOCAL_AGENT_PROTOCOL", 502, false),
    INTERNAL("E_LOCAL_AGENT_INTERNAL", 500, false);

    private final String wire;
    private final int httpStatus;
    private final boolean retryable;

    LocalAgentErrorCode(String wire, int httpStatus, boolean retryable) {
        this.wire = wire;
        this.httpStatus = httpStatus;
        this.retryable = retryable;
    }

    public String wire() {
        return wire;
    }

    public int httpStatus() {
        return httpStatus;
    }

    public boolean retryable() {
        return retryable;
    }
}
