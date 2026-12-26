package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 服务端保存的待确认创建方案；payload/result 为 JSON 字符串，不存确认凭证明文。 */
public record ConfirmationProposal(
        String proposalId,
        String planId,
        String batchId,
        int targetIndex,
        String tenantId,
        String principalId,
        String workspaceId,
        String mainSessionId,
        ConfirmationKind kind,
        ConfirmationStatus status,
        String payloadJson,
        String confirmTokenHash,
        Instant expiresAt,
        Instant createdAt,
        Instant confirmedAt,
        Instant completedAt,
        String claimId,
        String claimedBy,
        Instant leaseUntil,
        String errorCode,
        String errorMessage,
        String resultJson) {

    public ConfirmationProposal {
        DomainChecks.requireId(proposalId, "proposalId");
        if (planId != null) {
            DomainChecks.requireId(planId, "planId");
        }
        if (batchId != null) {
            DomainChecks.requireId(batchId, "batchId");
        }
        if (targetIndex < 0) {
            throw new IllegalArgumentException("targetIndex 不能为负");
        }
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requireId(mainSessionId, "mainSessionId");
        DomainChecks.requirePresent(kind, "kind");
        DomainChecks.requirePresent(status, "status");
        DomainChecks.requireText(payloadJson, "payloadJson");
        DomainChecks.requirePresent(expiresAt, "expiresAt");
        DomainChecks.requirePresent(createdAt, "createdAt");
        if (errorCode != null) {
            DomainChecks.requireText(errorCode, "errorCode");
        }
    }

    public boolean pending() {
        return status == ConfirmationStatus.PENDING;
    }

    public boolean expired(Instant now) {
        return !status.terminal() && !expiresAt.isAfter(now);
    }
}
