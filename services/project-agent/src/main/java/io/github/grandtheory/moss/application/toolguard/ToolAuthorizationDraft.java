package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;

/** 待写入的授权事实；与可选审批在同一次 store.record 中原子提交。 */
public record ToolAuthorizationDraft(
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

    public ToolAuthorization toAuthorization() {
        return new ToolAuthorization(id, actor, sessionId, turnId, toolCallId, tool,
                scope, risk, path, argsDigest, resource, decision, reason, approvalId, createdAt);
    }
}
