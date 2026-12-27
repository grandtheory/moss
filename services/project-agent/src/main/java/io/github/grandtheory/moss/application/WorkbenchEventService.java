package io.github.grandtheory.moss.application;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;

/** DSH 事件落库的入口；eventId 幂等，UI 只读产品投影。 */
public final class WorkbenchEventService {

    private final SessionEventStore events;

    public WorkbenchEventService(SessionEventStore events) {
        this.events = events;
    }

    public void append(SessionEvent event) {
        events.append(event);
    }

    public void appendAll(List<SessionEvent> batch) {
        events.appendAll(batch);
    }

    public List<SessionEvent> listAfter(String sessionId, long seq, int limit) {
        return events.listAfter(sessionId, seq, limit);
    }

    public Optional<SessionEvent> latestOfType(String sessionId, SessionEventType type) {
        return events.latestOfType(sessionId, type);
    }

    public Optional<SessionEvent> findByEventId(String eventId) {
        return events.findByEventId(eventId);
    }

    public long latestSeq(String sessionId) {
        return events.latestSeq(sessionId);
    }
}
