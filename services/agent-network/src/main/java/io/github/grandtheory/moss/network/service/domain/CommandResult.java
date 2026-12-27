package io.github.grandtheory.moss.network.service.domain;

import java.util.Map;

public record CommandResult(
        String commandId,
        String correlationId,
        CommandStatus status,
        boolean duplicate,
        Map<String, Object> result,
        String errorCode,
        String errorMessage,
        String resultRef) {

    public CommandResult {
        commandId = Checks.text(commandId, "commandId");
        status = Checks.present(status, "status");
        result = Checks.immutableMap(result);
    }

    public CommandResult(String commandId, String correlationId, CommandStatus status, boolean duplicate,
                         Map<String, Object> result, String errorCode) {
        this(commandId, correlationId, status, duplicate, result, errorCode, null, null);
    }
}
