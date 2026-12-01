package io.github.grandtheory.moss.harness;

import java.time.Duration;

/** Tool Guard 的宿主配置；默认关闭。 */
public record ToolGuardSettings(
        boolean enabled,
        boolean approvalsEnabled,
        Duration approvalTimeout,
        String tenantApproverPrincipalId) {

    public ToolGuardSettings {
        if (approvalTimeout == null || approvalTimeout.isZero() || approvalTimeout.isNegative()) {
            throw new IllegalArgumentException("approvalTimeout 必须大于 0");
        }
    }

    public static ToolGuardSettings disabled() {
        return new ToolGuardSettings(false, false, Duration.ofMinutes(5), null);
    }
}
