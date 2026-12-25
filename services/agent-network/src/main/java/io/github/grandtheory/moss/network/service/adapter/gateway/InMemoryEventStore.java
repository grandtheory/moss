package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.port.EventStore;
import io.github.grandtheory.moss.network.service.domain.AgentEvent;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

public final class InMemoryEventStore implements EventStore {
    private static final int MAX_EVENTS_PER_STREAM = 10_000;
    private final Map<String, StreamBuffer> streams = new ConcurrentHashMap<>();

    @Override
    public void append(String agentId, AgentEvent event) {
        StreamBuffer buffer = streams.computeIfAbsent(key(agentId, event.streamId()), k -> new StreamBuffer());
        buffer.append(event);
    }

    @Override
    public List<AgentEvent> list(String agentId, String streamId, long sinceSeq) {
        StreamBuffer buffer = streams.get(key(agentId, streamId));
        return buffer == null ? List.of() : buffer.after(sinceSeq);
    }

    @Override
    public long latestSeq(String agentId, String streamId) {
        StreamBuffer buffer = streams.get(key(agentId, streamId));
        return buffer == null ? 0 : buffer.latestSeq();
    }

    @Override
    public Snapshot snapshot(String agentId, String streamId, long sinceSeq) {
        StreamBuffer buffer = streams.get(key(agentId, streamId));
        return buffer == null ? new Snapshot(0L, List.of()) : buffer.snapshot(sinceSeq);
    }

    @Override
    public AutoCloseable subscribe(String agentId, String streamId, long sinceSeq, Consumer<AgentEvent> listener) {
        StreamBuffer buffer = streams.computeIfAbsent(key(agentId, streamId), k -> new StreamBuffer());
        return buffer.subscribe(sinceSeq, listener);
    }

    private static String key(String agentId, String streamId) {
        return agentId + "\u0000" + streamId;
    }

    private static final class StreamBuffer {
        private final TreeMap<Long, AgentEvent> events = new TreeMap<>();
        private final Set<String> eventIds = new LinkedHashSet<>();
        private final Set<Subscriber> subscribers = new HashSet<>();

        synchronized void append(AgentEvent event) {
            if (eventIds.contains(event.eventId())) {
                return;
            }
            if (!events.isEmpty() && event.sequence() <= events.lastKey()) {
                throw new io.github.grandtheory.moss.network.service.domain.NetworkException(
                        io.github.grandtheory.moss.network.service.domain.NetworkErrorCode.CONFLICT,
                        "event sequence must increase for stream " + event.streamId());
            }
            eventIds.add(event.eventId());
            events.put(event.sequence(), event);
            while (events.size() > MAX_EVENTS_PER_STREAM) {
                Map.Entry<Long, AgentEvent> evicted = events.pollFirstEntry();
                if (evicted != null) {
                    eventIds.remove(evicted.getValue().eventId());
                }
            }
            for (Subscriber subscriber : new ArrayList<>(subscribers)) {
                if (event.sequence() > subscriber.sinceSeq) {
                    try {
                        subscriber.listener.accept(event);
                    } catch (RuntimeException ignored) {
                        subscribers.remove(subscriber);
                    }
                }
            }
        }

        synchronized List<AgentEvent> after(long sinceSeq) {
            List<AgentEvent> result = new ArrayList<>();
            for (Map.Entry<Long, AgentEvent> entry : events.tailMap(sinceSeq, false).entrySet()) {
                result.add(entry.getValue());
            }
            return List.copyOf(result);
        }

        synchronized long latestSeq() {
            return events.isEmpty() ? 0 : events.lastKey();
        }

        synchronized Snapshot snapshot(long sinceSeq) {
            List<AgentEvent> result = new ArrayList<>();
            for (Map.Entry<Long, AgentEvent> entry : events.tailMap(sinceSeq, false).entrySet()) {
                result.add(entry.getValue());
            }
            return new Snapshot(events.isEmpty() ? 0 : events.lastKey(), List.copyOf(result));
        }

        synchronized AutoCloseable subscribe(long sinceSeq, Consumer<AgentEvent> listener) {
            Subscriber subscriber = new Subscriber(sinceSeq, listener);
            subscribers.add(subscriber);
            for (Map.Entry<Long, AgentEvent> entry : events.tailMap(sinceSeq, false).entrySet()) {
                try {
                    listener.accept(entry.getValue());
                } catch (RuntimeException ignored) {
                    subscribers.remove(subscriber);
                    break;
                }
            }
            return () -> {
                synchronized (StreamBuffer.this) {
                    subscribers.remove(subscriber);
                }
            };
        }
    }

    private record Subscriber(long sinceSeq, Consumer<AgentEvent> listener) {
    }
}
