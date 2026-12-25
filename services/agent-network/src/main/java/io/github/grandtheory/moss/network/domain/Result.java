package io.github.grandtheory.moss.network.domain;

import java.util.Map;

public record Result(
        String commandId,
        ResultStatus status,
        boolean duplicate,
        Map<String, Object> payload,
        AgentError error) {

    public Result {
        NetworkChecks.text(commandId, "commandId");
        NetworkChecks.present(status, "status");
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }

    public static Result success(String commandId, Map<String, Object> payload, boolean duplicate) {
        return new Result(commandId, ResultStatus.SUCCESS, duplicate, payload, null);
    }

    public static Result failure(String commandId, AgentError error, boolean duplicate) {
        return new Result(commandId, ResultStatus.FAILURE, duplicate, Map.of(), error);
    }
}
