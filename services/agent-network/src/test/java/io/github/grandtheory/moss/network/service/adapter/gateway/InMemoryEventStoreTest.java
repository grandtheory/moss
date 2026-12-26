package io.github.grandtheory.moss.network.service.adapter.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.grandtheory.moss.network.service.domain.AgentEvent;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class InMemoryEventStoreTest {
    @Test
    void duplicateEventIdIsIdempotentButNonIncreasingSequenceConflicts() {
        InMemoryEventStore store = new InMemoryEventStore();
        AgentEvent first = event("evt-1", 1);
        store.append("agent-a", first);
        store.append("agent-a", event("evt-1", 1));
        assertThat(store.list("agent-a", "stream-1", 0)).containsExactly(first);

        assertThatThrownBy(() -> store.append("agent-a", event("evt-2", 1)))
                .isInstanceOf(NetworkException.class)
                .extracting(exception -> ((NetworkException) exception).code())
                .isEqualTo(NetworkErrorCode.CONFLICT);
        assertThatThrownBy(() -> store.append("agent-a", event("evt-old", 0)))
                .isInstanceOf(NetworkException.class)
                .extracting(exception -> ((NetworkException) exception).code())
                .isEqualTo(NetworkErrorCode.VALIDATION);
    }

    @Test
    void evictedEventIdsAndPayloadsShareBoundedWindow() {
        InMemoryEventStore store = new InMemoryEventStore();
        for (int sequence = 1; sequence <= 10_001; sequence++) {
            store.append("agent-a", event("evt-" + sequence, sequence));
        }
        List<AgentEvent> retained = store.list("agent-a", "stream-1", 0);
        assertThat(retained).hasSize(10_000);
        assertThat(retained.get(0).sequence()).isEqualTo(2L);
        assertThat(store.latestSeq("agent-a", "stream-1")).isEqualTo(10_001L);

        // Reprocessing an evicted old event is rejected as a protocol conflict, not acked again.
        assertThatThrownBy(() -> store.append("agent-a", event("evt-1", 1)))
                .isInstanceOf(NetworkException.class)
                .extracting(exception -> ((NetworkException) exception).code())
                .isEqualTo(NetworkErrorCode.CONFLICT);
    }

    private static AgentEvent event(String eventId, long sequence) {
        return new AgentEvent(eventId, "stream-1", sequence, null, null, Map.of("n", sequence),
                Instant.EPOCH);
    }
}
