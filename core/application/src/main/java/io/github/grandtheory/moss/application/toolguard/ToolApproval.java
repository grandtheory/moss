package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;

/** 一次 ask 的审批状态。 */
public record ToolApproval(
        String id,
        String authorizationId,
        ApprovalState state,
        String requesterPrincipalId,
        String resourceOwnerPrincipalId,
        String approverPrincipalId,
        Instant expiresAt,
        String decidedBy,
        Instant decidedAt,
        Instant consumedAt,
        Instant createdAt) {
}
