package io.github.grandtheory.moss.application.audit;

import java.time.Instant;

/** 一条 Web turn 的审计事实；正文仍由 DSH session log 保存。 */
public record WebTurn(
        String turnId,
        String sessionId,
        String tenantId,
        String principalId,
        String workspaceId,
        String agentId,
        long dshTurn,
        String status,
        Instant authorizedAt,
        Instant endedAt) {

    public WebTurn {
        requireText(turnId, "turnId");
        requireText(sessionId, "sessionId");
        requireText(tenantId, "tenantId");
        requireText(principalId, "principalId");
        requireText(workspaceId, "workspaceId");
        requireText(agentId, "agentId");
        if (dshTurn < 1) {
            throw new IllegalArgumentException("dshTurn 必须大于 0");
        }
        requireText(status, "status");
        if (authorizedAt == null) {
            throw new IllegalArgumentException("authorizedAt 不能为空");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }
}
