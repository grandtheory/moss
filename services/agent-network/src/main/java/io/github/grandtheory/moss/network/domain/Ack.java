package io.github.grandtheory.moss.network.domain;

import java.time.Instant;

public record Ack(
        String commandId,
        boolean accepted,
        boolean duplicate,
        long inboxSeq,
        Instant receivedAt) {

    public Ack {
        NetworkChecks.text(commandId, "commandId");
        NetworkChecks.present(receivedAt, "receivedAt");
        if (inboxSeq < 0) {
            throw new IllegalArgumentException("inboxSeq 不能为负");
        }
    }
}
