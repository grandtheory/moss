package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public record AgentEvent(
        String eventId,
        String streamId,
        long sequence,
        String commandId,
        String correlationId,
        Map<String, Object> payload,
        Instant receivedAt) {

    public AgentEvent {
        eventId = Checks.text(eventId, "eventId");
        streamId = Checks.text(streamId, "streamId");
        if (sequence <= 0) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "sequence must be positive");
        }
        commandId = Checks.optional(commandId, "commandId");
        correlationId = Checks.optional(correlationId, "correlationId");
        payload = Checks.immutableMap(payload);
        receivedAt = receivedAt == null ? Instant.EPOCH : receivedAt;
    }
}
