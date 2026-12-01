package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import io.github.grandtheory.moss.application.toolguard.ApprovalState;
import io.github.grandtheory.moss.application.toolguard.ToolApproval;
import io.github.grandtheory.moss.application.toolguard.ToolApprovalDraft;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorization;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorizationDraft;
import io.github.grandtheory.moss.application.toolguard.ToolGuardStore;

/** 开发/测试用授权/审批/派发表；生产由 PG 实现。 */
public class InMemoryToolGuardStore implements ToolGuardStore {

    private final Map<String, ToolAuthorization> authorizations = new HashMap<>();
    private final Map<String, String> byToolCall = new HashMap<>();
    private final Map<String, ToolApproval> approvals = new HashMap<>();
    private final Map<String, Instant> dispatches = new HashMap<>();

    @Override
    public synchronized ToolAuthorization record(ToolAuthorizationDraft draft,
                                                 ToolApprovalDraft approvalOrNull) {
        String toolCallKey = draft.turnId() + "|" + draft.toolCallId();
        if (authorizations.containsKey(draft.id()) || byToolCall.containsKey(toolCallKey)) {
            throw new IllegalStateException("duplicate authorization");
        }
        ToolAuthorization authorization = draft.toAuthorization();
        authorizations.put(authorization.id(), authorization);
        byToolCall.put(toolCallKey, authorization.id());
        if (approvalOrNull != null) {
            approvals.put(approvalOrNull.id(), approvalOrNull.toPending());
        }
        return authorization;
    }

    @Override
    public synchronized Optional<ToolAuthorization> find(String authorizationId) {
        return Optional.ofNullable(authorizations.get(authorizationId));
    }

    @Override
    public synchronized Optional<ToolAuthorization> findByToolCall(
            String turnId, String toolCallId) {
        String id = byToolCall.get(turnId + "|" + toolCallId);
        return id == null ? Optional.empty() : Optional.ofNullable(authorizations.get(id));
    }

    @Override
    public synchronized Optional<ToolApproval> findApproval(String approvalId) {
        return Optional.ofNullable(approvals.get(approvalId));
    }

    @Override
    public synchronized ToolApproval decideApproval(String approvalId,
                                                    String approverPrincipalId,
                                                    boolean approved, Instant at) {
        ToolApproval current = approvals.get(approvalId);
        if (current == null) {
            throw new IllegalStateException("approval not found");
        }
        if (current.state() != ApprovalState.PENDING) {
            throw new IllegalStateException("approval not pending");
        }
        if (!at.isBefore(current.expiresAt())) {
            ToolApproval expired = copy(current, ApprovalState.EXPIRED, current.decidedBy(),
                    current.decidedAt(), current.consumedAt());
            approvals.put(approvalId, expired);
            return expired;
        }
        ToolApproval decided = copy(current,
                approved ? ApprovalState.APPROVED : ApprovalState.DENIED,
                approverPrincipalId, at, current.consumedAt());
        approvals.put(approvalId, decided);
        return decided;
    }

    @Override
    public synchronized ToolApproval expireApproval(String approvalId, Instant at) {
        ToolApproval current = approvals.get(approvalId);
        if (current == null) {
            throw new IllegalStateException("approval not found");
        }
        if (current.state() != ApprovalState.PENDING || at.isBefore(current.expiresAt())) {
            return current;
        }
        ToolApproval expired = copy(current, ApprovalState.EXPIRED,
                current.decidedBy(), current.decidedAt(), current.consumedAt());
        approvals.put(approvalId, expired);
        return expired;
    }

    @Override
    public synchronized boolean isDispatched(String authorizationId) {
        return dispatches.containsKey(authorizationId);
    }

    @Override
    public synchronized void markDispatched(String authorizationId, Instant at) {
        if (dispatches.putIfAbsent(authorizationId, at) != null) {
            throw new IllegalStateException("already dispatched");
        }
        ToolAuthorization authorization = authorizations.get(authorizationId);
        if (authorization != null && authorization.approvalId() != null) {
            ToolApproval approval = approvals.get(authorization.approvalId());
            if (approval != null && approval.state() == ApprovalState.APPROVED) {
                approvals.put(approval.id(), copy(approval, approval.state(),
                        approval.decidedBy(), approval.decidedAt(), at));
            }
        }
    }

    private static ToolApproval copy(ToolApproval approval, ApprovalState state,
                                     String decidedBy, Instant decidedAt, Instant consumedAt) {
        return new ToolApproval(approval.id(), approval.authorizationId(), state,
                approval.requesterPrincipalId(), approval.resourceOwnerPrincipalId(),
                approval.approverPrincipalId(), approval.expiresAt(),
                decidedBy, decidedAt, consumedAt, approval.createdAt());
    }
}
