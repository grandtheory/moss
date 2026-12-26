package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;
import io.github.grandtheory.moss.projectagent.gateway.GatewayOutbound;

/** T5.5/T7.3：订阅重放、实时合并、unsubscribe、ack 与重连补发。 */
class ProjectAgentEventPublisherTest {

    @Test
    void replayFromCursorMergesLiveEventsStrictlyIncreasing() {
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        List<SessionEvent> stored = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            stored.add(appendEvent(events, "s_replay", "evt-" + i, "title-" + i));
        }
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        outbound.established = true;
        publisher.bind(outbound);
        publisher.subscribe("sub-1", "session:s_replay", 10L);
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactlyElementsOf(stored.subList(10, 30).stream()
                        .map(SessionEvent::seq).toList());
        assertThat(outbound.events).allSatisfy(wire ->
                assertThat(wire.streamId()).isEqualTo("session:s_replay"));

        SessionEvent live = appendEvent(events, "s_replay", "evt-live", "live");
        publisher.onEvent(live);
        assertThat(outbound.events).hasSize(21);
        assertThat(outbound.events.getLast().sequence()).isEqualTo(live.seq());
        long previous = Long.MIN_VALUE;
        for (RecordingOutbound.Wire event : outbound.events) {
            assertThat(event.sequence()).isGreaterThan(previous);
            previous = event.sequence();
        }

        // 不可见 session 的 subscribe 被忽略。
        RecordingOutbound blocked = new RecordingOutbound();
        EventPublisher restricted = new EventPublisher(events,
                new EventProjector(null, null), sessionId -> false);
        restricted.bind(blocked);
        restricted.subscribe("sub-hidden", "session:s_replay", 0L);
        assertThat(blocked.events).isEmpty();
    }

    @Test
    void ackAndReconnectResendOnlyUnacked() {
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        outbound.established = true;
        publisher.bind(outbound);

        SessionEvent first = appendEvent(events, "s_ack", "evt-1", "one");
        publisher.onEvent(first);
        assertThat(outbound.events).hasSize(1);

        outbound.established = false;
        publisher.onDisconnected();
        SessionEvent second = appendEvent(events, "s_ack", "evt-2", "two");
        publisher.onEvent(second);
        assertThat(outbound.events).hasSize(1);

        outbound.established = true;
        publisher.onConnected();
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(first.seq(), first.seq(), second.seq());

        publisher.onEventAck("session:s_ack", first.eventId(), first.seq());
        publisher.onEventAck("session:s_ack", first.eventId(), first.seq());
        outbound.established = false;
        publisher.onDisconnected();
        outbound.established = true;
        publisher.onConnected();
        List<Long> seqs = outbound.events.stream()
                .map(RecordingOutbound.Wire::sequence).toList();
        assertThat(seqs.subList(3, seqs.size())).containsExactly(second.seq());

        publisher.onEventAck("session:s_ack", second.eventId(), second.seq());
        outbound.established = false;
        publisher.onDisconnected();
        outbound.established = true;
        publisher.onConnected();
        assertThat(outbound.events).hasSize(4);
    }

    @Test
    void unsubscribeStopsInProgressReplay() throws Exception {
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        for (int i = 0; i < 30; i++) {
            appendEvent(events, "s_unsub", "evt-u-" + i, "title-" + i);
        }
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        BlockingOutbound outbound = new BlockingOutbound();
        publisher.bind(outbound);
        Thread replay = Thread.ofVirtual().start(
                () -> publisher.subscribe("sub-u", "session:s_unsub", 0L));
        assertThat(outbound.sent.await(2, TimeUnit.SECONDS)).isTrue();
        publisher.unsubscribe("sub-u");
        outbound.release.countDown();
        replay.join(3000);
        assertThat(replay.isAlive()).isFalse();
        assertThat(outbound.events.size()).isLessThan(30);
        assertThat(outbound.events).hasSize(1);
    }

    private static SessionEvent appendEvent(WorkbenchEventService events, String sessionId,
                                            String eventId, String title) {
        Map<String, Object> payload = Map.of("title", title, "previousTitle", "old");
        String json = io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(payload);
        events.append(new SessionEvent(0, eventId, "t_default", "p_alice", null,
                sessionId, SessionEventType.SESSION_TITLE_CHANGED, json, Instant.now()));
        return events.findByEventId(eventId).orElseThrow();
    }

    static final class RecordingOutbound implements GatewayOutbound {
        final List<Wire> events = new CopyOnWriteArrayList<>();
        volatile boolean established;

        @Override
        public boolean isEstablished() {
            return established;
        }

        @Override
        public boolean sendEvent(String eventId, String streamId, long sequence,
                                 String commandId, String correlationId,
                                 Map<String, Object> envelope) {
            events.add(new Wire(eventId, streamId, sequence, envelope));
            return true;
        }

        record Wire(String eventId, String streamId, long sequence,
                    Map<String, Object> envelope) {
        }
    }

    private static final class BlockingOutbound implements GatewayOutbound {
        final List<RecordingOutbound.Wire> events = new CopyOnWriteArrayList<>();
        final CountDownLatch sent = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);

        @Override
        public boolean isEstablished() {
            return true;
        }

        @Override
        public boolean sendEvent(String eventId, String streamId, long sequence,
                                 String commandId, String correlationId,
                                 Map<String, Object> envelope) {
            events.add(new RecordingOutbound.Wire(eventId, streamId, sequence, envelope));
            if (first.compareAndSet(true, false)) {
                sent.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
            return true;
        }
    }
}
