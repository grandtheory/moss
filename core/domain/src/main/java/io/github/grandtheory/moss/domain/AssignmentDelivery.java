package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** Assignment 的一次投递/租约事实；v37 内置 server 节点只产生 attempt 1。 */
public record AssignmentDelivery(
        String deliveryId,
        String assignmentId,
        String nodeId,
        int attemptNo,
        String leaseId,
        Instant dispatchedAt,
        Instant ackedAt,
        Instant leaseExpiresAt,
        Instant failedAt,
        String failureCode,
        Instant reconciledAt) {

    public AssignmentDelivery {
        DomainChecks.requireId(deliveryId, "deliveryId");
        DomainChecks.requireId(assignmentId, "assignmentId");
        DomainChecks.requireId(nodeId, "nodeId");
        if (attemptNo <= 0) {
            throw new IllegalArgumentException("attemptNo 必须大于 0");
        }
        if (leaseId != null) {
            DomainChecks.requireId(leaseId, "leaseId");
        }
        if (ackedAt != null && dispatchedAt == null) {
            throw new IllegalArgumentException("ackedAt 必须晚于 dispatchedAt");
        }
        if (failedAt != null && (failureCode == null || failureCode.isBlank())) {
            throw new IllegalArgumentException("failedAt 必须同时有 failureCode");
        }
    }

    public AssignmentDelivery dispatch(Instant at, Instant leaseExpires) {
        DomainChecks.requirePresent(at, "dispatchedAt");
        return new AssignmentDelivery(deliveryId, assignmentId, nodeId, attemptNo, leaseId,
                at, ackedAt, leaseExpires, failedAt, failureCode, reconciledAt);
    }

    public AssignmentDelivery ack(Instant at) {
        DomainChecks.requirePresent(at, "ackedAt");
        if (dispatchedAt == null) {
            throw new IllegalStateException("delivery 尚未 dispatch，不能 ack");
        }
        if (ackedAt != null) {
            return this;
        }
        return new AssignmentDelivery(deliveryId, assignmentId, nodeId, attemptNo, leaseId,
                dispatchedAt, at, leaseExpiresAt, failedAt, failureCode, reconciledAt);
    }

    public AssignmentDelivery fail(Instant at, String code) {
        DomainChecks.requirePresent(at, "failedAt");
        DomainChecks.requireText(code, "failureCode");
        if (failedAt != null) {
            return this;
        }
        return new AssignmentDelivery(deliveryId, assignmentId, nodeId, attemptNo, leaseId,
                dispatchedAt, ackedAt, leaseExpiresAt, at, code, reconciledAt);
    }

    public AssignmentDelivery reconcile(Instant at) {
        DomainChecks.requirePresent(at, "reconciledAt");
        if (reconciledAt != null) {
            return this;
        }
        return new AssignmentDelivery(deliveryId, assignmentId, nodeId, attemptNo, leaseId,
                dispatchedAt, ackedAt, leaseExpiresAt, failedAt, failureCode, at);
    }
}
