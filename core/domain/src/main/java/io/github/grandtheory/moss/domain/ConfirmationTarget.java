package io.github.grandtheory.moss.domain;

/** 确认方案目标（规范化字段）；不存确认凭证。 */
public record ConfirmationTarget(
        String title,
        String description,
        String label,
        String brief,
        String taskId,
        String taskRef,
        String nodeId,
        String projectDir,
        String proposedTaskId,
        String proposedSessionId,
        String requestId,
        String messageId,
        String anchorMessageId,
        String anchorTurn) {

    public ConfirmationTarget {
        if (title != null && title.isBlank()) {
            title = null;
        }
        if (description != null && description.isBlank()) {
            description = null;
        }
        if (label != null && label.isBlank()) {
            label = null;
        }
        if (brief != null && brief.isBlank()) {
            brief = null;
        }
    }
}
