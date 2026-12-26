package io.github.grandtheory.moss.network.service.adapter.http;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class ApiModels {
    private ApiModels() {
    }

    public record ErrorEnvelope(ErrorDetail error) {
    }

    public record ErrorDetail(String code, String message, boolean retryable, String correlationId) {
    }

    public record AgentDescriptor(
            String agentId,
            String agentType,
            String runtimeRef,
            String displayName,
            String description,
            String instructions,
            String protocolVersion,
            String catalogVersion,
            Map<String, Object> capabilitySummary,
            boolean listed,
            String health,
            Instant registeredAt,
            Instant updatedAt,
            Instant revokedAt,
            Map<String, Object> metadata) {
    }

    public record AgentPage(List<AgentDescriptor> items, String nextCursor) {
    }

    public record OperationSummary(
            String name,
            String version,
            String description,
            String sideEffect,
            List<String> requiredActions,
            boolean idempotent,
            Map<String, Object> metadata) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommandSubmission(
            String operation,
            Map<String, Object> args,
            Map<String, Object> headers,
            String idempotencyKey,
            String correlationId,
            Instant deadlineAt) {
    }

    public record CommandOutcome(
            String commandId,
            String correlationId,
            String status,
            boolean duplicate,
            Map<String, Object> result,
            String errorCode,
            String errorMessage,
            String resultRef) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record RegisterInstanceRequest(
            String agentId,
            String agentType,
            String runtimeRef,
            String displayName,
            String description,
            String instructions,
            String protocolVersion,
            String catalogVersion,
            Map<String, Object> capabilitySummary,
            Boolean listed,
            Map<String, Object> metadata) {
    }

    public record IssuedCredential(
            String credentialId,
            String agentId,
            String token,
            Instant issuedAt,
            Instant expiresAt) {
    }

    public record GatewayView(
            String gatewayId,
            String protocolVersion,
            String endpoint,
            String status,
            Map<String, Object> capabilities,
            Map<String, Object> metadata,
            Instant registeredAt,
            Instant updatedAt,
            Instant revokedAt) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CreateRelationRequest(
            String relationType,
            String fromAgentId,
            String toAgentId,
            Map<String, Object> attributes) {
    }
}
