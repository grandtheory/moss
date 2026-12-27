package io.github.grandtheory.moss.portal.node;

import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;

import io.github.grandtheory.moss.application.NodeAssignmentService;
import io.github.grandtheory.moss.application.NodeHandshakeException;
import io.github.grandtheory.moss.application.NodePolicy;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.NodeTransport;
import io.github.grandtheory.moss.domain.NodeBinding;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.harness.NodeConnectionHub;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** `/node-gateway` 的握手、心跳、命令响应、事件入账与流回调分派。 */
@Service
public class NodeGatewayService {

    private static final Logger log = LoggerFactory.getLogger(NodeGatewayService.class);

    private final NodeRegistryService registry;
    private final NodeConnectionHub hub;
    private final NodeAssignmentService assignments;
    private final NodeProxyTunnel proxyTunnel;
    private final NodePolicy policy;
    private final PortalAuditService audit;
    private final int maxFrameBytes;

    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    public NodeGatewayService(MossAssembly assembly, NodeProxyTunnel proxyTunnel,
                              MossPortalProperties properties) {
        this.registry = assembly.nodeRegistryService();
        this.hub = assembly.nodeConnections();
        this.assignments = assembly.nodeAssignmentService();
        this.policy = assembly.nodePolicy();
        this.audit = assembly.portalAudit();
        this.proxyTunnel = proxyTunnel;
        this.maxFrameBytes = properties.nodes().maxFrameBytes();
    }

    private final class Connection {
        final String sessionId;
        final WebSocketSession session;
        volatile boolean helloReceived;
        volatile boolean closed;
        volatile String nodeId;
        volatile NodeBinding binding;
        volatile NodeTransport transport;

        Connection(WebSocketSession session) {
            this.sessionId = session.getId();
            this.session = new ConcurrentWebSocketSessionDecorator(
                    session, 10_000, 1_048_576);
        }

        synchronized void send(Map<String, Object> frame) {
            if (closed || !session.isOpen()) {
                return;
            }
            try {
                session.sendMessage(new TextMessage(NodeJson.write(frame)));
            } catch (Exception failure) {
                throw new IllegalStateException("node send failed", failure);
            }
        }

        void close(int code, String reason) {
            if (closed) {
                return;
            }
            closed = true;
            try {
                session.close(new CloseStatus(code, reason));
            } catch (Exception ignored) {
            }
        }
    }

    public void onOpen(WebSocketSession session) {
        Connection connection = new Connection(session);
        session.getAttributes().put("moss.node.connection", connection);
        connections.put(session.getId(), connection);
        Thread.startVirtualThread(() -> {
            try {
                Thread.sleep(5_000);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
            if (!connection.helloReceived && !connection.closed) {
                connection.close(4003, "hello_timeout");
            }
        });
    }

    public void onText(WebSocketSession raw, String payload) {
        Connection connection = (Connection) raw.getAttributes().get("moss.node.connection");
        if (connection == null || connection.closed) {
            return;
        }
        if (payload == null || payload.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                > maxFrameBytes) {
            connection.close(1009, "frame_too_large");
            return;
        }
        Map<String, Object> frame;
        try {
            frame = NodeJson.parseObject(payload);
        } catch (RuntimeException invalid) {
            sendError(connection, "E_COMMAND_INVALID", "JSON 帧不合法");
            if (!connection.helloReceived) {
                connection.close(4003, "hello_required");
            }
            return;
        }
        try {
            if (!connection.helloReceived) {
                handleHello(connection, frame);
            } else {
                handleFrame(connection, frame);
            }
        } catch (RuntimeException failure) {
            log.warn("moss node gateway frame failed node={} type={}",
                    connection.nodeId, frame.get("type"), failure);
        }
    }

    private void handleHello(Connection connection, Map<String, Object> frame) {
        String type = NodeJson.text(frame, "type");
        if (!"node.hello".equals(type)) {
            sendFrame(connection, Map.of(
                    "type", "node.hello.reject", "code", "E_HELLO_INVALID",
                    "message", "首帧必须是 node.hello"));
            connection.close(4003, "hello_required");
            return;
        }
        NodeRegistryService.HelloRequest request = new NodeRegistryService.HelloRequest(
                NodeJson.text(frame, "protocol"),
                NodeJson.text(frame, "pairingCode"),
                NodeJson.text(frame, "nodeId"),
                NodeJson.text(frame, "nodeToken"),
                NodeJson.text(frame, "nodeName"),
                NodeJson.text(frame, "agentVersion"),
                NodeJson.text(frame, "dshVersion"),
                NodeJson.text(frame, "mossHome"),
                frame.get("capabilities") == null ? "{}" : NodeJson.write(frame.get("capabilities")),
                frame.get("lastEventSeq") instanceof Number n ? n.longValue() : null);
        NodeRegistryService.HelloAck ack;
        try {
            ack = registry.authenticate(request);
        } catch (NodeHandshakeException rejected) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("type", "node.hello.reject");
            body.put("code", rejected.code());
            body.put("message", rejected.getMessage());
            if (rejected.minAgentVersion() != null) {
                body.put("minAgentVersion", rejected.minAgentVersion());
            }
            if (rejected.minDshVersion() != null) {
                body.put("minDshVersion", rejected.minDshVersion());
            }
            sendFrame(connection, body);
            connection.close(4001, "hello_rejected");
            return;
        } catch (RuntimeException failure) {
            log.warn("moss node hello failed", failure);
            sendFrame(connection, Map.of(
                    "type", "node.hello.reject", "code", "E_INTERNAL",
                    "message", "节点接入失败"));
            connection.close(4001, "hello_failed");
            return;
        }
        Map<String, Object> ackFrame = new LinkedHashMap<>();
        ackFrame.put("type", "node.hello.ack");
        ackFrame.put("nodeId", ack.nodeId());
        if (ack.nodeToken() != null) {
            ackFrame.put("nodeToken", ack.nodeToken());
        }
        ackFrame.put("reconnected", ack.reconnected());
        ackFrame.put("heartbeatIntervalMs", ack.heartbeatIntervalMs());
        ackFrame.put("offlineAfterMs", ack.offlineAfterMs());
        ackFrame.put("portalTime", Instant.now().toString());
        ackFrame.put("minAgentVersion", ack.minAgentVersion());
        ackFrame.put("minDshVersion", ack.minDshVersion());
        connection.nodeId = ack.nodeId();
        connection.helloReceived = true;
        connection.binding = registry.binding(ack.nodeId()).orElse(null);
        NodeTransport transport = new NodeTransport() {
            @Override
            public void send(Map<String, Object> outbound) {
                connection.send(outbound);
            }

            @Override
            public void close(int code, String reason) {
                if (ack.nodeId().equals(connection.nodeId)) {
                    connection.close(code, reason);
                }
            }
        };
        connection.transport = transport;
        hub.attach(ack.nodeId(), transport);
        sendFrame(connection, ackFrame);
        if (connection.binding != null) {
            Map<String, Object> probe = assignments.probeForNode(
                    connection.binding.tenantId(), connection.binding.principalId(),
                    ack.nodeId());
            if (probe != null) {
                transport.send(probe);
            }
        }
        log.info("moss node attached node={} reconnected={}", ack.nodeId(), ack.reconnected());
    }

    private void handleFrame(Connection connection, Map<String, Object> frame) {
        String type = NodeJson.text(frame, "type");
        if (type == null) {
            return;
        }
        if ("node.heartbeat".equals(type)) {
            handleHeartbeat(connection, frame);
            return;
        }
        if (type.startsWith("proxy.")) {
            proxyTunnel.onFrame(connection.nodeId, frame);
            return;
        }
        if (type.startsWith("file.download.")) {
            handleFileStream(connection, frame, type);
            return;
        }
        if (frame.containsKey("requestId") && (type.endsWith(".result") || "error".equals(type))) {
            if (hub.completeResponse(connection.nodeId, frame)) {
                return;
            }
        }
        if (isEventType(type)) {
            Map<String, Object> enriched = new LinkedHashMap<>(frame);
            if (connection.binding != null) {
                enriched.putIfAbsent("tenantId", connection.binding.tenantId());
                enriched.putIfAbsent("principalId", connection.binding.principalId());
            }
            NodeAssignmentService.EventResult result =
                    assignments.handleEvent(connection.nodeId, enriched);
            if (result.ack() && result.eventId() != null) {
                sendFrame(connection, Map.of("type", "event.ack", "eventId", result.eventId()));
            }
            return;
        }
        hub.completeResponse(connection.nodeId, frame);
    }

    private void handleHeartbeat(Connection connection, Map<String, Object> frame) {
        try {
            Object capabilities = frame.get("capabilities");
            String capabilitiesJson = capabilities == null ? null
                    : capabilities instanceof String s ? s : NodeJson.write(capabilities);
            registry.touchHeartbeat(connection.nodeId,
                    NodeJson.text(frame, "agentVersion"),
                    NodeJson.text(frame, "dshVersion"),
                    NodeJson.text(frame, "mossHome"),
                    capabilitiesJson);
        } catch (RuntimeException invalid) {
            registry.touchHeartbeat(connection.nodeId);
        }
        boolean revoked = connection.binding != null && registry.statusOfNode(
                connection.binding.tenantId(), connection.binding.principalId(),
                connection.nodeId) == NodeStatus.REVOKED;
        Map<String, Object> ack = new LinkedHashMap<>();
        ack.put("type", "node.heartbeat.ack");
        ack.put("serverTime", Instant.now().toString());
        ack.put("revoked", revoked);
        sendFrame(connection, ack);
        if (revoked) {
            connection.close(4002, "revoked");
        }
    }

    private static boolean isEventType(String type) {
        return switch (type) {
            case "assignment.accepted", "assignment.rejected", "assignment.started",
                    "turn.event", "assignment.report", "probe.result",
                    "session.meta", "session.turn" -> true;
            default -> false;
        };
    }

    private void handleFileStream(Connection connection, Map<String, Object> frame, String type) {
        if ("file.download.chunk".equals(type)) {
            Map<String, Object> copy = new LinkedHashMap<>(frame);
            Object raw = frame.get("dataBase64");
            if (raw != null) {
                try {
                    copy.put("data", Base64.getDecoder().decode(raw.toString()));
                } catch (IllegalArgumentException invalid) {
                    copy.put("data", new byte[0]);
                }
            }
            hub.onStreamChunk(connection.nodeId, copy);
            if (Boolean.TRUE.equals(frame.get("last"))) {
                hub.onStreamEnd(connection.nodeId, copy);
            }
            return;
        }
        if ("file.download.end".equals(type)) {
            hub.onStreamEnd(connection.nodeId, frame);
            return;
        }
        if ("file.download.error".equals(type)) {
            hub.onStreamError(connection.nodeId, frame);
        }
    }

    private void sendError(Connection connection, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("type", "error");
        body.put("code", code);
        body.put("message", message);
        sendFrame(connection, body);
    }

    private void sendFrame(Connection connection, Map<String, Object> frame) {
        try {
            connection.send(frame);
        } catch (RuntimeException failure) {
            connection.close(1011, "send_failed");
        }
    }

    public void onClose(WebSocketSession session) {
        Connection connection = (Connection) session.getAttributes().get("moss.node.connection");
        if (connection == null) {
            connection = connections.remove(session.getId());
        } else {
            connections.remove(session.getId(), connection);
        }
        if (connection == null) {
            return;
        }
        connection.closed = true;
        if (connection.nodeId != null && connection.transport != null) {
            hub.detach(connection.nodeId, connection.transport);
        }
        if (connection.nodeId != null) {
            try {
                registry.touchHeartbeat(connection.nodeId);
            } catch (RuntimeException ignored) {
                // 节点已删除/撤销等场景不阻塞连接清理。
            }
            try {
                assignments.clearNodeRuntime(connection.nodeId);
            } catch (RuntimeException ignored) {
                // 清理运行态失败不阻塞连接清理。
            }
        }
    }

    public void disconnectNode(String nodeId) {
        hub.disconnect(nodeId, 4002, "revoked");
    }
}
