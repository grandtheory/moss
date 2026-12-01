package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;

/** 待写入的 pending 审批。 */
public record ToolApprovalDraft(
        String id,
        String authorizationId,
        String requesterPrincipalId,
        String resourceOwnerPrincipalId,
        String approverPrincipalId,
        Instant expiresAt,
        Instant createdAt) {

    public ToolApproval toPending() {
        return new ToolApproval(id, authorizationId, ApprovalState.PENDING,
                requesterPrincipalId, resourceOwnerPrincipalId, approverPrincipalId,
                expiresAt, null, null, null, createdAt);
    }
}
