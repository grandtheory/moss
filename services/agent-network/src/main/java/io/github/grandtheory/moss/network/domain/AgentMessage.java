package io.github.grandtheory.moss.network.domain;

import java.time.Instant;

/** 协议的最小 message 帧；网络只传输，不解释业务内容。 */
public record AgentMessage(
        String messageId,
        String correlationId,
        String fromAgentId,
        String toAgentId,
        String content,
        Instant sentAt) {

    public AgentMessage {
        NetworkChecks.text(messageId, "messageId");
        NetworkChecks.text(fromAgentId, "fromAgentId");
        NetworkChecks.text(toAgentId, "toAgentId");
        content = content == null ? "" : content;
        NetworkChecks.present(sentAt, "sentAt");
    }
}
