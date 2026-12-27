package io.github.grandtheory.moss.application.toolguard;

/** 一次工具调用的身份；由 token 绑定提供，不信任请求 body。 */
public record ToolActor(
        String tenantId,
        String principalId,
        String workspaceId,
        String agentId) {

    public ToolActor {
        requireText(tenantId, "tenantId");
        requireText(principalId, "principalId");
        requireText(workspaceId, "workspaceId");
        requireText(agentId, "agentId");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }
}
