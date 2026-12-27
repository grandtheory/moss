package io.github.grandtheory.moss.application.toolguard;

/** 工具执行前的平台授权入口。 */
public interface ToolAuthorizer {

    ToolDecision authorize(ToolRequest request);
}
