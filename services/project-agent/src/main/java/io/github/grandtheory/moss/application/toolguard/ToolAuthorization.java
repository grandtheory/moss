package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;

/** 一次授权的审计事实；只追加。 */
public record ToolAuthorization(
        String id,
        ToolActor actor,
        String sessionId,
        String turnId,
        String toolCallId,
        String tool,
        ToolScope scope,
        ToolRisk risk,
        String path,
        String argsDigest,
        ResourceRef resource,
        ToolDecision.Outcome decision,
        String reason,
        String approvalId,
        Instant createdAt) {
}
