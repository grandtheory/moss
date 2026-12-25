package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public record AuditRecord(
        Long auditId,
        Instant occurredAt,
        String action,
        AuditDecision decision,
        String reason,
        String sourceRef,
        String agentId,
        String gatewayId,
        String commandId,
        String correlationId,
        String source,
        String remoteAddr,
        String requestId,
        Map<String, Object> metadata) {

    public AuditRecord {
        occurredAt = Checks.instant(occurredAt, "occurredAt");
        action = Checks.text(action, "action");
        decision = Checks.present(decision, "decision");
        source = source == null || source.isBlank() ? "SYSTEM" : source;
        metadata = Checks.immutableMap(metadata);
    }

    public AuditRecord withId(long id) {
        return new AuditRecord(id, occurredAt, action, decision, reason, sourceRef, agentId,
                gatewayId, commandId, correlationId, source, remoteAddr, requestId, metadata);
    }
}
