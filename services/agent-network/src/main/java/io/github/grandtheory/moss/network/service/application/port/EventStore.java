package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentEvent;
import java.util.List;
import java.util.function.Consumer;

public interface EventStore {
    void append(String agentId, AgentEvent event);

    List<AgentEvent> list(String agentId, String streamId, long sinceSeq);

    long latestSeq(String agentId, String streamId);

    /** Atomically reads latestSeq and events after sinceSeq for one stream. */
    Snapshot snapshot(String agentId, String streamId, long sinceSeq);

    AutoCloseable subscribe(String agentId, String streamId, long sinceSeq, Consumer<AgentEvent> listener);

    record Snapshot(long latestSeq, List<AgentEvent> events) {
    }
}
