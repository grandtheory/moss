package io.github.grandtheory.moss.domain;

/** 确认方案执行结果引用；不存正文/凭证。 */
public record ConfirmationResult(
        String taskId,
        String sessionId,
        String assignmentId,
        String projectDir,
        String nodeId,
        String message) {
}
