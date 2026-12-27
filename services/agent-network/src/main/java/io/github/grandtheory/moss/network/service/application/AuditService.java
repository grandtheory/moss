package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.AuditStore;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.AuditRecord;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.Map;

public final class AuditService {
    private static final System.Logger LOG = System.getLogger(AuditService.class.getName());
    private final AuditStore store;
    private final Clock clock;

    public AuditService(AuditStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public void append(String action, AuditDecision decision, String reason, String sourceRef,
                       String agentId, String gatewayId, String commandId, String correlationId,
                       String source, String remoteAddr, String requestId, Map<String, Object> metadata) {
        store.append(new AuditRecord(null, clock.instant(), action, decision, reason, sourceRef,
                agentId, gatewayId, commandId, correlationId, source, remoteAddr, requestId, metadata));
    }

    /** Best-effort audit write for paths where the state transition is already committed. */
    public void safeAppend(String action, AuditDecision decision, String reason, String sourceRef,
                           String agentId, String gatewayId, String commandId, String correlationId,
                           String source, String remoteAddr, String requestId, Map<String, Object> metadata) {
        try {
            append(action, decision, reason, sourceRef, agentId, gatewayId, commandId, correlationId,
                    source, remoteAddr, requestId, metadata);
        } catch (RuntimeException exception) {
            LOG.log(System.Logger.Level.WARNING, "audit append failed: " + action, exception);
        }
    }

    public List<AuditRecord> list() {
        return store.list();
    }
}
