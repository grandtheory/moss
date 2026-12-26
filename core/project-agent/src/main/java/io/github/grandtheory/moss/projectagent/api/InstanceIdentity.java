package io.github.grandtheory.moss.projectagent.api;

/** Project Agent 实例配置解析出的归属身份（来自 PrincipalContext）。 */
public record InstanceIdentity(
        String tenantId,
        String principalId,
        String workspaceId,
        String agentId) {
}
