package io.github.grandtheory.moss.network.service.adapter.gateway;

import java.io.IOException;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;

public final class GatewaySession {
    private final WebSocketSession socket;
    private final String agentId;
    private final String credentialId;
    private final String gatewayId;
    private final AtomicBoolean closeNotified = new AtomicBoolean();
    private volatile String connectionId;
    private volatile long epoch;
    private volatile Instant lastHeartbeatAt;
    private volatile String closeReason;
    private volatile boolean established;
    private volatile boolean ready;
    private volatile boolean closed;

    GatewaySession(WebSocketSession socket, String agentId, String credentialId, String gatewayId,
                   Instant now) {
        this.socket = socket;
        this.agentId = agentId;
        this.credentialId = credentialId;
        this.gatewayId = gatewayId;
        this.lastHeartbeatAt = now;
    }

    public String socketId() {
        return socket.getId();
    }

    public String agentId() {
        return agentId;
    }

    public String credentialId() {
        return credentialId;
    }

    public String gatewayId() {
        return gatewayId;
    }

    boolean markCloseNotified() {
        return closeNotified.compareAndSet(false, true);
    }

    public String connectionId() {
        return connectionId;
    }

    public long epoch() {
        return epoch;
    }

    public Instant lastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public String closeReason() {
        return closeReason;
    }

    public boolean established() {
        return established;
    }

    public boolean ready() {
        return ready;
    }

    void markReady(Instant now) {
        this.ready = true;
        this.lastHeartbeatAt = now;
    }

    public boolean closed() {
        return closed || !socket.isOpen();
    }

    void establish(String connectionId, long epoch, Instant now) {
        this.connectionId = connectionId;
        this.epoch = epoch;
        this.lastHeartbeatAt = now;
        this.established = true;
    }

    void touch(Instant now) {
        this.lastHeartbeatAt = now;
    }

    synchronized void send(Map<String, Object> frame) throws IOException {
        if (closed()) {
            throw new IOException("websocket session is closed");
        }
        socket.sendMessage(new TextMessage(GatewayFrameCodec.write(frame)));
    }

    void close(int code, String reason) {
        this.closeReason = reason == null ? "CLOSED" : reason;
        closeSocket(code, this.closeReason);
    }

    private void closeSocket(int code, String reason) {
        if (closed) {
            return;
        }
        closed = true;
        try {
            if (socket.isOpen()) {
                socket.close(new CloseStatus(code, reason));
            }
        } catch (IOException | RuntimeException ignored) {
            // best effort close
        }
    }

    void markClosed() {
        this.closed = true;
    }
}
