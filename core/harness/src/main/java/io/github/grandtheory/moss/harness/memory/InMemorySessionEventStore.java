package io.github.grandtheory.moss.harness.memory;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;

/** 契约测试与无数据库模式用的 append-only 事件表。 */
public final class InMemorySessionEventStore implements SessionEventStore {

    private final Map<String, SessionEvent> byEventId = new ConcurrentHashMap<>();
    private final AtomicLong sequence = new AtomicLong();

    @Override
    public synchronized void append(SessionEvent event) {
        if (byEventId.containsKey(event.eventId())) {
            return;
        }
        long seq = event.seq() > 0 ? event.seq() : sequence.incrementAndGet();
        sequence.accumulateAndGet(seq, Math::max);
        byEventId.put(event.eventId(), new SessionEvent(
                seq, event.eventId(), event.tenantId(), event.principalId(),
                event.taskId(), event.sessionId(), event.type(),
                event.payload(), event.occurredAt(),
                event.assignmentId(), event.source(), event.messageId()));
    }

    @Override
    public synchronized void appendAll(List<SessionEvent> batch) {
        for (SessionEvent event : batch) {
            append(event);
        }
    }

    @Override
    public List<SessionEvent> listAfter(String sessionId, long seq, int limit) {
        return byEventId.values().stream()
                .filter(event -> event.sessionId().equals(sessionId))
                .filter(event -> event.seq() > seq)
                .sorted(Comparator.comparingLong(SessionEvent::seq))
                .limit(Math.max(0, limit))
                .toList();
    }

    @Override
    public Optional<SessionEvent> latestOfType(String sessionId, SessionEventType type) {
        return byEventId.values().stream()
                .filter(event -> event.sessionId().equals(sessionId))
                .filter(event -> event.type() == type)
                .max(Comparator.comparingLong(SessionEvent::seq));
    }

    @Override
    public Optional<SessionEvent> findByEventId(String eventId) {
        return Optional.ofNullable(byEventId.get(eventId));
    }

    @Override
    public long latestSeq(String sessionId) {
        return byEventId.values().stream()
                .filter(event -> event.sessionId().equals(sessionId))
                .mapToLong(SessionEvent::seq)
                .max()
                .orElse(0L);
    }
}
