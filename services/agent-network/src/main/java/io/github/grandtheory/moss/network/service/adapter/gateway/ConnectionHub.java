package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.port.LiveSessionControl;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import org.springframework.web.socket.WebSocketSession;

public final class ConnectionHub implements LiveSessionControl {
    private final Map<String, GatewaySession> byConnection = new ConcurrentHashMap<>();
    private final Map<String, GatewaySession> byAgent = new ConcurrentHashMap<>();
    private final Map<String, GatewaySession> bySocket = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, Map<String, Subscription>> subscriptions = new ConcurrentHashMap<>();
    private final Clock clock;
    private final long heartbeatTimeoutMs;

    public ConnectionHub(Clock clock, long heartbeatTimeoutMs) {
        this.clock = clock;
        this.heartbeatTimeoutMs = heartbeatTimeoutMs;
    }

    public GatewaySession attach(WebSocketSession socket, String agentId, String credentialId, String gatewayId) {
        GatewaySession session = new GatewaySession(socket, agentId, credentialId, gatewayId, clock.instant());
        bySocket.put(socket.getId(), session);
        return session;
    }

    public Optional<GatewaySession> bySocketId(String socketId) {
        return Optional.ofNullable(bySocket.get(socketId));
    }

    public Optional<GatewaySession> byAgent(String agentId) {
        return routable(byAgent.get(agentId));
    }

    public Optional<GatewaySession> byConnection(String connectionId) {
        return routable(byConnection.get(connectionId));
    }

    private Optional<GatewaySession> routable(GatewaySession session) {
        if (session == null || session.closed() || !session.established() || !session.ready()) {
            return Optional.empty();
        }
        return fresh(session, clock.instant()) ? Optional.of(session) : Optional.empty();
    }

    private boolean fresh(GatewaySession session, Instant now) {
        return !now.isAfter(session.lastHeartbeatAt().plusMillis(heartbeatTimeoutMs));
    }

    /**
     * Activate a session after ConnectionRegistry.open allocated connectionId/epoch.
     * The session is not routable until markReady() is called after hello.ack is sent.
     */
    public void activate(GatewaySession session, String connectionId, long epoch) {
        GatewaySession previous;
        synchronized (this) {
            session.establish(connectionId, epoch, clock.instant());
            previous = byAgent.put(session.agentId(), session);
            byConnection.put(connectionId, session);
        }
        if (previous != null && previous != session) {
            remove(previous);
            previous.close(4409, "SUPERSEDED");
        }
    }

    public void markReady(GatewaySession session) {
        if (session == null || session.closed()) {
            return;
        }
        session.markReady(clock.instant());
    }

    public boolean isCurrent(String connectionId, long epoch) {
        GatewaySession session = byConnection.get(connectionId);
        return session != null && session.established() && session.ready() && !session.closed()
                && session.epoch() == epoch
                && byAgent.get(session.agentId()) == session
                && fresh(session, clock.instant());
    }

    public boolean touch(GatewaySession session) {
        if (session == null || !session.established() || session.closed()) {
            return false;
        }
        if (byAgent.get(session.agentId()) != session) {
            return false;
        }
        Instant now = clock.instant();
        if (!fresh(session, now)) {
            return false;
        }
        session.touch(now);
        return true;
    }

    public void remove(GatewaySession session) {
        if (session == null) {
            return;
        }
        bySocket.remove(session.socketId());
        if (session.connectionId() != null) {
            byConnection.remove(session.connectionId(), session);
        }
        byAgent.remove(session.agentId(), session);
    }

    public List<GatewaySession> sessions() {
        return new ArrayList<>(new LinkedHashMap<>(byAgent).values());
    }

    /** Called after hello.ack so reconnecting agents first see the handshake completion frame. */
    public void resumeSubscriptions(GatewaySession session) {
        Map<String, Subscription> current = subscriptions.get(session.agentId());
        if (current == null) {
            return;
        }
        for (Subscription subscription : new ArrayList<>(current.values())) {
            sendQuietly(session, subscribeFrame(session, subscription));
        }
    }

    @Override
    public Optional<ConnectionRef> closeAgent(String agentId, String reason) {
        GatewaySession session = byAgent.remove(agentId);
        if (session == null) {
            return Optional.empty();
        }
        ConnectionRef ref = new ConnectionRef(session.connectionId(), session.epoch(), session.gatewayId());
        remove(session);
        session.close(closeCodeFor(reason), reason);
        return Optional.of(ref);
    }

    @Override
    public Optional<ConnectionRef> closeCredential(String agentId, String credentialId, String reason) {
        GatewaySession session = byAgent.get(agentId);
        if (session == null || !credentialId.equals(session.credentialId())
                || !byAgent.remove(agentId, session)) {
            return Optional.empty();
        }
        ConnectionRef ref = new ConnectionRef(session.connectionId(), session.epoch(), session.gatewayId());
        remove(session);
        session.close(closeCodeFor(reason), reason);
        return Optional.of(ref);
    }

    @Override
    public void closeGateway(String gatewayId, String reason) {
        for (GatewaySession session : sessions()) {
            if (gatewayId == null || gatewayId.isBlank() || gatewayId.equals(session.gatewayId())) {
                remove(session);
                session.close(closeCodeFor(reason), reason);
            }
        }
    }

    private static int closeCodeFor(String reason) {
        if ("SUPERSEDED".equals(reason)) {
            return 4409;
        }
        if ("REVOKED".equals(reason) || "UNAUTHORIZED".equals(reason)) {
            return 4401;
        }
        if ("UNSUPPORTED_PROTOCOL".equals(reason)) {
            return 4400;
        }
        if ("HEARTBEAT_TIMEOUT".equals(reason)) {
            return 4408;
        }
        if ("GATEWAY_OFFLINE".equals(reason) || "GATEWAY_RESTART".equals(reason)
                || "GATEWAY_NOT_ACTIVE".equals(reason)) {
            return 1013;
        }
        return 1011;
    }

    @Override
    public void subscribe(String agentId, String subscriptionId, String streamId, Long sinceSeq) {
        long cursor = sinceSeq == null ? 0L : sinceSeq;
        Subscription subscription = new Subscription(subscriptionId, streamId, cursor);
        subscriptions.computeIfAbsent(agentId, key -> new ConcurrentHashMap<>())
                .put(subscriptionId, subscription);
        byAgent(agentId).ifPresent(session -> sendQuietly(session, subscribeFrame(session, subscription)));
    }

    @Override
    public void unsubscribe(String agentId, String subscriptionId) {
        Map<String, Subscription> agentSubs = subscriptions.get(agentId);
        Subscription removed = agentSubs == null ? null : agentSubs.remove(subscriptionId);
        if (agentSubs != null && agentSubs.isEmpty()) {
            subscriptions.remove(agentId, agentSubs);
        }
        byAgent(agentId).ifPresent(session -> {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("v", 1);
            frame.put("type", "unsubscribe");
            frame.put("subscriptionId", subscriptionId);
            if (removed != null) {
                frame.put("streamId", removed.streamId);
            }
            frame.put("connectionId", session.connectionId());
            frame.put("epoch", session.epoch());
            sendQuietly(session, frame);
        });
    }

    @Override
    public void updateSubscriptionCursor(String agentId, String subscriptionId, long sequence) {
        Map<String, Subscription> agentSubs = subscriptions.get(agentId);
        if (agentSubs == null) {
            return;
        }
        agentSubs.computeIfPresent(subscriptionId, (key, subscription) -> {
            if (sequence > subscription.cursor) {
                subscription.cursor = sequence;
            }
            return subscription;
        });
    }

    @Override
    public boolean credentialInUse(String agentId, String credentialId) {
        GatewaySession session = byAgent.get(agentId);
        return session != null && credentialId.equals(session.credentialId());
    }

    @Override
    public boolean isOnline(String agentId) {
        GatewaySession session = byAgent(agentId).orElse(null);
        if (session == null) {
            return false;
        }
        Instant now = clock.instant();
        return !now.isAfter(session.lastHeartbeatAt().plusMillis(heartbeatTimeoutMs));
    }

    private static Map<String, Object> subscribeFrame(GatewaySession session, Subscription subscription) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "subscribe");
        frame.put("subscriptionId", subscription.subscriptionId);
        frame.put("streamId", subscription.streamId);
        if (subscription.cursor > 0) {
            frame.put("sinceSeq", subscription.cursor);
        }
        frame.put("connectionId", session.connectionId());
        frame.put("epoch", session.epoch());
        return frame;
    }

    private static void sendQuietly(GatewaySession session, Map<String, Object> frame) {
        try {
            session.send(frame);
        } catch (Exception ignored) {
            // connection may disappear concurrently; the close callback cleans up
        }
    }

    private static final class Subscription {
        private final String subscriptionId;
        private final String streamId;
        private volatile long cursor;

        private Subscription(String subscriptionId, String streamId, long cursor) {
            this.subscriptionId = subscriptionId;
            this.streamId = streamId;
            this.cursor = cursor;
        }
    }
}
