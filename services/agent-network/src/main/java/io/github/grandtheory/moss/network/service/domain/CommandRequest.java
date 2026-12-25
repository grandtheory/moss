package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public record CommandRequest(
        String targetAgentId,
        String operation,
        Map<String, Object> args,
        Map<String, Object> headers,
        String idempotencyKey,
        String correlationId,
        Instant deadlineAt) {

    public CommandRequest {
        targetAgentId = Checks.text(targetAgentId, "targetAgentId");
        operation = Checks.text(operation, "operation");
        args = Checks.immutableMap(args);
        headers = Checks.immutableMap(headers);
        idempotencyKey = Checks.optional(idempotencyKey, "idempotencyKey");
        correlationId = Checks.optional(correlationId, "correlationId");
    }
}
