package io.github.grandtheory.moss.portal.localagent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;

/** 本地 Agent 审计：复用 portal_events，只写安全原因码/agentId/operation/streamId。 */
public final class LocalAgentAudit {

    private static final Logger log = LoggerFactory.getLogger(LocalAgentAudit.class);
    private static final int MAX_DETAIL_VALUE = 160;

    private final PortalAuditService audit;

    public LocalAgentAudit(PortalAuditService audit) {
        this.audit = audit;
    }

    public void invoked(String tenantId, String principalId, String agentId,
                        String operation, boolean ok, String errorCode) {
        String detail = "agent=" + safe(agentId)
                + ";op=" + safe(operation)
                + ";result=" + (ok ? "OK" : "FAILED:" + safe(errorCode == null ? "ERROR" : errorCode));
        record(tenantId, principalId, PortalEventType.LOCAL_AGENT_INVOKED, detail);
    }

    public void denied(String tenantId, String principalId, String agentId, String reason) {
        String detail = "agent=" + safe(agentId) + ";reason=" + safe(reason);
        record(tenantId, principalId, PortalEventType.LOCAL_AGENT_DENIED, detail);
    }

    public void streamSubscribed(String tenantId, String principalId, String agentId,
                                 String streamId) {
        String detail = "agent=" + safe(agentId) + ";stream=" + safe(streamId);
        record(tenantId, principalId, PortalEventType.LOCAL_AGENT_STREAM_SUBSCRIBED, detail);
    }

    private void record(String tenantId, String principalId, PortalEventType type, String detail) {
        try {
            audit.record(tenantId, principalId, "grandtheory", null, type, detail);
        } catch (RuntimeException failure) {
            log.error("portal audit failed type={} principal={}", type, principalId, failure);
        }
    }

    /** 去除控制字符并截断，避免审计 detail 被任意输入污染。 */
    static String safe(String value) {
        if (value == null) {
            return "";
        }
        String cleaned = value.replaceAll("[\\p{Cntrl}\\r\\n\\t]", "_").trim();
        if (cleaned.length() > MAX_DETAIL_VALUE) {
            cleaned = cleaned.substring(0, MAX_DETAIL_VALUE);
        }
        return cleaned;
    }
}
