package io.github.grandtheory.moss.network.domain;

import java.time.Instant;
import java.util.Map;

public record CommandEnvelope(
        String commandId,
        String correlationId,
        String idempotencyKey,
        String targetAgentId,
        String operation,
        Map<String, Object> args,
        ResourceScope resourceScope,
        AuthContext authContext,
        Instant createdAt,
        Instant deadlineAt) {

    public CommandEnvelope {
        NetworkChecks.text(commandId, "commandId");
        NetworkChecks.text(correlationId, "correlationId");
        NetworkChecks.text(idempotencyKey, "idempotencyKey");
        NetworkChecks.text(targetAgentId, "targetAgentId");
        NetworkChecks.text(operation, "operation");
        args = args == null ? Map.of() : Map.copyOf(args);
        resourceScope = resourceScope == null ? ResourceScope.empty() : resourceScope;
        NetworkChecks.present(authContext, "authContext");
        createdAt = createdAt == null ? Instant.EPOCH : createdAt;
    }

    public CommandEnvelope withCommandId(String nextCommandId) {
        return new CommandEnvelope(nextCommandId, correlationId, idempotencyKey, targetAgentId,
                operation, args, resourceScope, authContext, createdAt, deadlineAt);
    }
}
