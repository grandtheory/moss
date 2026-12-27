package io.github.grandtheory.moss.network.domain;

import java.time.Instant;

public record AgentAuditRecord(
        String tenantId,
        String principalId,
        String contextId,
        String agentId,
        String action,
        String operation,
        AuditDecision decision,
        String reason,
        String correlationId,
        Instant occurredAt) {

    public AgentAuditRecord {
        NetworkChecks.text(tenantId, "tenantId");
        NetworkChecks.text(principalId, "principalId");
        NetworkChecks.text(action, "action");
        NetworkChecks.present(decision, "decision");
        NetworkChecks.present(occurredAt, "occurredAt");
    }
}
