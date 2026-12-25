package io.github.grandtheory.moss.network.domain;

public record AgentError(
        AgentErrorCode code,
        String message,
        boolean retryable,
        String correlationId) {

    public AgentError {
        NetworkChecks.present(code, "code");
        message = message == null ? code.wire() : message;
    }
}
