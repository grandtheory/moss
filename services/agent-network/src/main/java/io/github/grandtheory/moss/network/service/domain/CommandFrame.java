package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.Map;

public record CommandFrame(
        String commandId,
        String correlationId,
        String idempotencyKey,
        String sourceRef,
        String sourceAgentId,
        String targetAgentId,
        String operation,
        Map<String, Object> args,
        Map<String, Object> headers,
        Instant deadlineAt) {

    public CommandFrame {
        commandId = Checks.text(commandId, "commandId");
        sourceRef = Checks.text(sourceRef, "sourceRef");
        targetAgentId = Checks.text(targetAgentId, "targetAgentId");
        operation = Checks.text(operation, "operation");
        args = Checks.immutableMap(args);
        headers = Checks.immutableMap(headers);
    }
}
