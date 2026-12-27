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

import cn.grandtheory.lattice.sdk.node.EventReplaySink;
import cn.grandtheory.lattice.sdk.node.StreamEvent;
import cn.grandtheory.lattice.sdk.node.SubscribeRequest;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.projectagent.events.EventProjector;
import io.github.grandtheory.moss.projectagent.events.EventPublisher;

/** T5.5/T7.3：订阅重放、实时合并、取消与统一 publish 通道。 */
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
        publisher.bind(outbound);
        publisher.replay(subscribe("sub-1", "session:s_replay", 10L), activeSink());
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
        restricted.replay(subscribe("sub-hidden", "session:s_replay", 0L), activeSink());
        assertThat(blocked.events).isEmpty();
    }

    @Test
    void publishFailureStopsWithoutAdvancingAndRetriesSameSequence() {
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        RecordingOutbound outbound = new RecordingOutbound();
        publisher.bind(outbound);
        outbound.rejectPublish = true;

        SessionEvent first = appendEvent(events, "s_retry", "evt-1", "one");
        publisher.onEvent(first);
        assertThat(outbound.events).isEmpty();

        outbound.rejectPublish = false;
        publisher.onEvent(first);
        assertThat(outbound.events).extracting(RecordingOutbound.Wire::sequence)
                .containsExactly(first.seq());
    }

    @Test
    void cancelledReplayStopsInProgressReplay() throws Exception {
        WorkbenchEventService events = new WorkbenchEventService(new InMemorySessionEventStore());
        for (int i = 0; i < 30; i++) {
            appendEvent(events, "s_unsub", "evt-u-" + i, "title-" + i);
        }
        EventPublisher publisher = new EventPublisher(events, new EventProjector(null, null));
        BlockingOutbound outbound = new BlockingOutbound();
        publisher.bind(outbound);
        AtomicBoolean cancelled = new AtomicBoolean(false);
        EventReplaySink replaySink = new EventReplaySink() {
            @Override
            public boolean send(StreamEvent event) {
                throw new AssertionError("replay must publish through LatticeNode.publish");
            }

            @Override
            public boolean isCancelled() {
                return cancelled.get();
            }
        };
        Thread replay = Thread.ofVirtual().start(
                () -> publisher.replay(subscribe("sub-u", "session:s_unsub", 0L), replaySink));
        assertThat(outbound.sent.await(2, TimeUnit.SECONDS)).isTrue();
        cancelled.set(true);
        outbound.release.countDown();
        replay.join(3000);
        assertThat(replay.isAlive()).isFalse();
        assertThat(outbound.events).hasSize(1);
    }

    private static EventReplaySink activeSink() {
        return new EventReplaySink() {
            @Override
            public boolean send(StreamEvent event) {
                throw new AssertionError("replay must publish through LatticeNode.publish");
            }

            @Override
            public boolean isCancelled() {
                return false;
            }
        };
    }

    private static SubscribeRequest subscribe(String subscriptionId, String streamId,
                                              long sinceSeq) {
        return new SubscribeRequest(subscriptionId, streamId, sinceSeq, "conn-1", 1L, Map.of());
    }

    private static SessionEvent appendEvent(WorkbenchEventService events, String sessionId,
                                            String eventId, String title) {
        Map<String, Object> payload = Map.of("title", title, "previousTitle", "old");
        String json = io.github.grandtheory.moss.projectagent.api.JsonSupport.toJson(payload);
        events.append(new SessionEvent(0, eventId, "t_default", "p_alice", null,
                sessionId, SessionEventType.SESSION_TITLE_CHANGED, json, Instant.now()));
        return events.findByEventId(eventId).orElseThrow();
    }

    static final class RecordingOutbound implements EventPublisher.EventSink {
        final List<Wire> events = new CopyOnWriteArrayList<>();
        volatile boolean rejectPublish;

        @Override
        public void publish(StreamEvent event) {
            if (rejectPublish) {
                throw new IllegalStateException("publish rejected");
            }
            events.add(new Wire(event.eventId(), event.streamId(), event.sequence(),
                    event.payload()));
        }

        record Wire(String eventId, String streamId, long sequence,
                    Map<String, Object> envelope) {
        }
    }

    private static final class BlockingOutbound implements EventPublisher.EventSink {
        final List<RecordingOutbound.Wire> events = new CopyOnWriteArrayList<>();
        final CountDownLatch sent = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicBoolean first = new AtomicBoolean(true);

        @Override
        public void publish(StreamEvent event) {
            events.add(new RecordingOutbound.Wire(event.eventId(), event.streamId(),
                    event.sequence(), event.payload()));
            if (first.compareAndSet(true, false)) {
                sent.countDown();
                try {
                    release.await(3, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }
}
