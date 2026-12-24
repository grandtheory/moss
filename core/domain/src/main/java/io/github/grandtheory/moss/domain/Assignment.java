package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 一笔 A2A Task 风格委托的控制事实；不存聊天正文，也不存 status/stage。
 *
 * <p>取消只追加事实；完整 brief 在 DSH，本记录只保留 {@code briefMessageId} 引用。
 */
public record Assignment(
        String assignmentId,
        String tenantId,
        String principalId,
        String workspaceId,
        String nodeId,
        String dispatcherSessionId,
        String targetSessionId,
        String requestId,
        AssignmentMode mode,
        String title,
        String briefMessageId,
        Instant createdAt,
        Instant cancelRequestedAt,
        Instant cancelledAt,
        String cancelReason) {

    public static final String DEFAULT_NODE = "server";
    public static final int TITLE_MAX = 200;
    public static final int CANCEL_REASON_MAX = 100;

    public Assignment {
        DomainChecks.requireId(assignmentId, "assignmentId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requireId(nodeId, "nodeId");
        DomainChecks.requireId(dispatcherSessionId, "dispatcherSessionId");
        DomainChecks.requireId(targetSessionId, "targetSessionId");
        DomainChecks.requireId(requestId, "requestId");
        DomainChecks.requirePresent(mode, "mode");
        DomainChecks.requirePresent(createdAt, "createdAt");
        if (title != null && title.codePointCount(0, title.length()) > TITLE_MAX) {
            throw new IllegalArgumentException("title 超过 " + TITLE_MAX + " 字符");
        }
        if (briefMessageId != null) {
            DomainChecks.requireId(briefMessageId, "briefMessageId");
        }
        if (cancelReason != null) {
            DomainChecks.requireText(cancelReason, "cancelReason");
            if (cancelReason.codePointCount(0, cancelReason.length()) > CANCEL_REASON_MAX) {
                throw new IllegalArgumentException("cancelReason 超过 " + CANCEL_REASON_MAX + " 字符");
            }
        }
        if (cancelledAt != null && cancelReason == null) {
            throw new IllegalArgumentException("cancelledAt 必须同时有 cancelReason");
        }
    }

    public Assignment requestCancel(Instant at) {
        DomainChecks.requirePresent(at, "cancelRequestedAt");
        if (cancelRequestedAt != null) {
            return this;
        }
        return new Assignment(assignmentId, tenantId, principalId, workspaceId, nodeId,
                dispatcherSessionId, targetSessionId, requestId, mode, title, briefMessageId,
                createdAt, at, cancelledAt, cancelReason);
    }

    public Assignment cancel(Instant at, String reason) {
        DomainChecks.requirePresent(at, "cancelledAt");
        DomainChecks.requireText(reason, "cancelReason");
        Instant requested = cancelRequestedAt == null ? at : cancelRequestedAt;
        return new Assignment(assignmentId, tenantId, principalId, workspaceId, nodeId,
                dispatcherSessionId, targetSessionId, requestId, mode, title, briefMessageId,
                createdAt, requested, at, reason);
    }

    public boolean cancelled() {
        return cancelledAt != null;
    }
}
