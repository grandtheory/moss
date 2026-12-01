package io.github.grandtheory.moss.application.toolguard;

/** 工具的资源边界；决定审批归 Moss 还是 DSH。 */
public enum ToolScope {
    /** 调用方自己的 workspace/会话；Moss 只做授权，self-consent 归 DSH。 */
    SELF,
    /** 另一个 Principal 的资源；需要资源所有者单次审批。 */
    CROSS_PRINCIPAL,
    /** 租户/外部资源；需要租户审批人单次审批。 */
    EXTERNAL
}
