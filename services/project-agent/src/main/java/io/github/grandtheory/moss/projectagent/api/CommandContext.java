package io.github.grandtheory.moss.projectagent.api;

import java.time.Instant;

/** 单条 command 的已认证上下文；sourceRef 只来自帧顶层。 */
public record CommandContext(
        String sourceRef,
        String commandId,
        String correlationId,
        Instant deadlineAt) {

    public CommandContext {
        sourceRef = sourceRef == null ? null : sourceRef;
        correlationId = correlationId == null || correlationId.isBlank() ? null : correlationId;
    }
}
