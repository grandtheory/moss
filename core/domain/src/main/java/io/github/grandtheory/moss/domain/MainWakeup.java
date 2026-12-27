package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 本地节点终态 Report 唤醒服务端 MAIN 的持久投递事实；不是任务队列。 */
public record MainWakeup(
        String wakeupId,
        String tenantId,
        String principalId,
        String mainSessionId,
        String assignmentId,
        String reportId,
        MainWakeupStatus status,
        int attempts,
        String claimedBy,
        String claimId,
        Instant claimedAt,
        Instant leaseUntil,
        Instant createdAt,
        Instant deliveredAt) {

    /** 单条唤醒最多认领次数；超过后不再阻塞后续唤醒。 */
    public static final int MAX_ATTEMPTS = 5;

    public MainWakeup {
        DomainChecks.requireId(wakeupId, "wakeupId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(mainSessionId, "mainSessionId");
        DomainChecks.requireId(assignmentId, "assignmentId");
        DomainChecks.requireId(reportId, "reportId");
        DomainChecks.requirePresent(status, "status");
        DomainChecks.requirePresent(createdAt, "createdAt");
        if (attempts < 0) {
            throw new IllegalArgumentException("attempts 不能为负");
        }
    }
}
