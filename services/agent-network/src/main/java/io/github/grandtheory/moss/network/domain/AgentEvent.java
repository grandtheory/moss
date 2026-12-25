package io.github.grandtheory.moss.network.domain;

import java.time.Instant;
import java.util.Map;

public record AgentEvent(
        String eventId,
        String streamId,
        long sequence,
        String type,
        String sourceAgentId,
        Instant occurredAt,
        Map<String, Object> payload) {

    public AgentEvent {
        NetworkChecks.text(eventId, "eventId");
        NetworkChecks.text(streamId, "streamId");
        if (sequence <= 0) {
            throw new IllegalArgumentException("sequence 必须为正");
        }
        NetworkChecks.text(type, "type");
        NetworkChecks.text(sourceAgentId, "sourceAgentId");
        NetworkChecks.present(occurredAt, "occurredAt");
        payload = payload == null ? Map.of() : Map.copyOf(payload);
    }
}
