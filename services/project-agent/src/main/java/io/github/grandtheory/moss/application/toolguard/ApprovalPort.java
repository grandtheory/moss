package io.github.grandtheory.moss.application.toolguard;

/** 审批通知出口；C2a no-op，C2b 接飞书。 */
public interface ApprovalPort {

    void notifyPending(ToolApproval approval);

    ApprovalPort NOOP = approval -> {
    };
}
