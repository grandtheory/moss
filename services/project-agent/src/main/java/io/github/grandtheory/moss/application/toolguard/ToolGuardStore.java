package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;
import java.util.Optional;

/** 授权、审批与派发的持久化；PG 实现负责同一事务。 */
public interface ToolGuardStore {

    ToolAuthorization record(ToolAuthorizationDraft authorization,
                             ToolApprovalDraft approvalOrNull);

    Optional<ToolAuthorization> find(String authorizationId);

    Optional<ToolAuthorization> findByToolCall(String turnId, String toolCallId);

    Optional<ToolApproval> findApproval(String approvalId);

    ToolApproval decideApproval(String approvalId, String approverPrincipalId,
                                boolean approved, Instant at);

    ToolApproval expireApproval(String approvalId, Instant at);

    boolean isDispatched(String authorizationId);

    void markDispatched(String authorizationId, Instant at);
}
