package io.github.grandtheory.moss.network.domain;

public final class AgentNetworkException extends RuntimeException {

    private final AgentErrorCode code;

    public AgentNetworkException(AgentErrorCode code, String message) {
        super(message == null ? code.wire() : message);
        this.code = NetworkChecks.present(code, "code");
    }

    public AgentErrorCode code() {
        return code;
    }

    public AgentError toError(String correlationId) {
        return new AgentError(code, getMessage(), false, correlationId);
    }
}
