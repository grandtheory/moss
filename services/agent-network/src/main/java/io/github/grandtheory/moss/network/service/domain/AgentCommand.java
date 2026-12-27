package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;

public record AgentCommand(
        String commandId,
        String correlationId,
        String idempotencyKey,
        String sourceRef,
        String sourceAgentId,
        String targetAgentId,
        String operation,
        String requestHash,
        CommandStatus status,
        String errorCode,
        String resultRef,
        int attempts,
        String connectionId,
        Long epoch,
        Instant createdAt,
        Instant routedAt,
        Instant ackedAt,
        Instant completedAt,
        Instant deadlineAt) {

    public AgentCommand {
        commandId = Checks.text(commandId, "commandId");
        correlationId = Checks.optional(correlationId, "correlationId");
        idempotencyKey = Checks.optional(idempotencyKey, "idempotencyKey");
        sourceRef = Checks.text(sourceRef, "sourceRef");
        sourceAgentId = Checks.optional(sourceAgentId, "sourceAgentId");
        targetAgentId = Checks.text(targetAgentId, "targetAgentId");
        operation = Checks.text(operation, "operation");
        requestHash = Checks.optional(requestHash, "requestHash");
        status = Checks.present(status, "status");
        attempts = Math.max(attempts, 1);
        createdAt = createdAt == null ? Instant.EPOCH : createdAt;
    }

    public AgentCommand routed(String connectionId, long epoch, Instant at) {
        return new AgentCommand(commandId, correlationId, idempotencyKey, sourceRef, sourceAgentId,
                targetAgentId, operation, requestHash, CommandStatus.ROUTED, errorCode, resultRef,
                attempts, connectionId, epoch, createdAt, at, ackedAt, completedAt, deadlineAt);
    }

    public AgentCommand acked(String connectionId, Long epoch, Instant at) {
        if (status.terminal()) {
            return this;
        }
        return new AgentCommand(commandId, correlationId, idempotencyKey, sourceRef, sourceAgentId,
                targetAgentId, operation, requestHash, CommandStatus.ACKED, errorCode, resultRef,
                attempts, connectionId == null ? this.connectionId : connectionId,
                epoch == null ? this.epoch : epoch, createdAt, routedAt, at, completedAt, deadlineAt);
    }

    public AgentCommand completed(CommandStatus terminal, String resultRef, String errorCode, Instant at) {
        if (status.terminal()) {
            return this;
        }
        if (!terminal.terminal()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "terminal status required");
        }
        return new AgentCommand(commandId, correlationId, idempotencyKey, sourceRef, sourceAgentId,
                targetAgentId, operation, requestHash, terminal, errorCode, resultRef, attempts,
                connectionId, epoch, createdAt, routedAt, ackedAt, at, deadlineAt);
    }
}
