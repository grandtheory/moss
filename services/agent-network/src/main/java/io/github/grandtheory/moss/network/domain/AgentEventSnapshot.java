package io.github.grandtheory.moss.network.domain;

import java.util.List;

public record AgentEventSnapshot(long latestEventSeq, List<AgentEvent> events) {

    public AgentEventSnapshot {
        if (latestEventSeq < 0) {
            throw new IllegalArgumentException("latestEventSeq 不能为负");
        }
        events = events == null ? List.of() : List.copyOf(events);
    }
}
