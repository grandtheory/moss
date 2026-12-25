package io.github.grandtheory.moss.network.service.application;

import io.github.grandtheory.moss.network.service.application.port.EventStore;
import io.github.grandtheory.moss.network.service.domain.AgentEvent;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

public final class EventService {
    private final EventStore store;
    private final Clock clock;

    public EventService(EventStore store, Clock clock) {
        this.store = store;
        this.clock = clock;
    }

    public AgentEvent publish(String agentId, String eventId, String streamId, long sequence,
                              String commandId, String correlationId, Map<String, Object> payload) {
        AgentEvent event = new AgentEvent(eventId, streamId, sequence, commandId, correlationId,
                payload, clock.instant());
        store.append(agentId, event);
        return event;
    }

    public List<AgentEvent> events(String agentId, String streamId, long sinceSeq) {
        return store.list(agentId, streamId, sinceSeq);
    }

    public Snapshot snapshot(String agentId, String streamId, long sinceSeq) {
        if (streamId == null || streamId.isBlank()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "streamId is required");
        }
        var snapshot = store.snapshot(agentId, streamId, sinceSeq);
        return new Snapshot(streamId, snapshot.latestSeq(), snapshot.events());
    }

    public AutoCloseable subscribe(String agentId, String streamId, long sinceSeq,
                                   Consumer<AgentEvent> listener) {
        if (streamId == null || streamId.isBlank()) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "streamId is required");
        }
        return store.subscribe(agentId, streamId, sinceSeq, listener);
    }

    public record Snapshot(String streamId, long latestEventSeq, List<AgentEvent> events) {
    }
}
