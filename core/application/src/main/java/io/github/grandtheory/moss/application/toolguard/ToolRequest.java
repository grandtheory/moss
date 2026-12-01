package io.github.grandtheory.moss.application.toolguard;

import java.nio.file.Path;

/** 一次工具授权请求；actor 与 workspaceRoot 来自 token 绑定。 */
public record ToolRequest(
        ToolActor actor,
        Path workspaceRoot,
        String sessionId,
        String toolCallId,
        String tool,
        String path,
        String argsDigest,
        ResourceRef resource) {

    public ToolRequest {
        if (actor == null) {
            throw new IllegalArgumentException("actor 不能为空");
        }
        if (workspaceRoot == null || !workspaceRoot.isAbsolute()) {
            throw new IllegalArgumentException("workspaceRoot 必须是绝对路径");
        }
        requireText(sessionId, "sessionId");
        requireText(toolCallId, "toolCallId");
        requireText(tool, "tool");
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }
}
