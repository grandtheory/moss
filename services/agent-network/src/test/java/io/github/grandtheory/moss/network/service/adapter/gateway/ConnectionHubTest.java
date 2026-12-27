package io.github.grandtheory.moss.network.service.adapter.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;
import org.springframework.web.socket.WebSocketSession;

class ConnectionHubTest {
    @Test
    void staleHeartbeatImmediatelyRemovesSessionFromRoutingAndFencing() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-25T12:00:00Z"));
        ConnectionHub hub = new ConnectionHub(clock, 1_000);
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("s-1");
        when(socket.isOpen()).thenReturn(true);

        GatewaySession session = hub.attach(socket, "agent-a", "cred-1", "gw-1");
        hub.activate(session, "conn-1", 1);
        hub.markReady(session);

        assertThat(hub.byAgent("agent-a")).contains(session);
        assertThat(hub.byConnection("conn-1")).contains(session);
        assertThat(hub.isCurrent("conn-1", 1)).isTrue();
        assertThat(hub.isOnline("agent-a")).isTrue();

        clock.advance(Duration.ofMillis(1_001));

        assertThat(hub.byAgent("agent-a")).isEmpty();
        assertThat(hub.byConnection("conn-1")).isEmpty();
        assertThat(hub.isCurrent("conn-1", 1)).isFalse();
        assertThat(hub.isOnline("agent-a")).isFalse();
        assertThat(hub.touch(session)).isFalse();
    }

    @Test
    void freshHeartbeatKeepsSessionRoutable() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-25T12:00:00Z"));
        ConnectionHub hub = new ConnectionHub(clock, 1_000);
        WebSocketSession socket = mock(WebSocketSession.class);
        when(socket.getId()).thenReturn("s-1");
        when(socket.isOpen()).thenReturn(true);

        GatewaySession session = hub.attach(socket, "agent-a", "cred-1", "gw-1");
        hub.activate(session, "conn-1", 1);
        hub.markReady(session);
        clock.advance(Duration.ofMillis(900));
        assertThat(hub.touch(session)).isTrue();
        clock.advance(Duration.ofMillis(900));

        assertThat(hub.isOnline("agent-a")).isTrue();
        assertThat(hub.isCurrent("conn-1", 1)).isTrue();
    }

    private static final class MutableClock extends Clock {
        private Instant now;

        private MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
