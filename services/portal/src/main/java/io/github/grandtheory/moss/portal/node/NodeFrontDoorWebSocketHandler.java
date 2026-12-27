package io.github.grandtheory.moss.portal.node;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.harness.MossAssembly;

/** 节点 origin 的 `/api/remote.mux`：通过 proxy.ws.* 隧道连接本机 DSH。 */
@Component
public class NodeFrontDoorWebSocketHandler extends TextWebSocketHandler {

    private static final String HANDLE = "moss.node.ws.handle";
    private static final String BROWSER = "moss.node.ws.browser";

    private final NodeProxyTunnel tunnel;
    private final NodeRegistryService registry;

    public NodeFrontDoorWebSocketHandler(MossAssembly assembly, NodeProxyTunnel tunnel) {
        this.tunnel = tunnel;
        this.registry = assembly.nodeRegistryService();
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String nodeId = (String) session.getAttributes().get(NodeAwareHandshakeInterceptor.NODE_ID);
        String tenantId = (String) session.getAttributes().get(NodeAwareHandshakeInterceptor.TENANT_ID);
        String principalId = (String) session.getAttributes()
                .get(NodeAwareHandshakeInterceptor.PRINCIPAL_ID);
        if (nodeId == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        try {
            registry.requireUsable(tenantId, principalId, nodeId);
        } catch (RuntimeException offline) {
            session.close(new CloseStatus(4001, "node_offline"));
            return;
        }
        WebSocketSession browser = new ConcurrentWebSocketSessionDecorator(
                session, 10_000, 1_048_576);
        session.getAttributes().put(BROWSER, browser);
        URI uri = session.getUri();
        String path = uri == null ? "/" : uri.getPath();
        String query = uri == null ? null : uri.getRawQuery();
        Map<String, String> headers = new LinkedHashMap<>();
        session.getHandshakeHeaders().forEach((name, values) -> {
            String lower = name.toLowerCase(Locale.ROOT);
            if (lower.equals("user-agent") || lower.equals("accept-language")
                    || lower.equals("origin")) {
                headers.put(name, values.isEmpty() ? "" : values.get(0));
            }
        });
        List<String> protocols = new ArrayList<>();
        String protocolHeader = session.getHandshakeHeaders().getFirst("Sec-WebSocket-Protocol");
        if (protocolHeader != null && !protocolHeader.isBlank()) {
            for (String part : protocolHeader.split(",")) {
                if (!part.isBlank()) {
                    protocols.add(part.trim());
                }
            }
        }
        NodeProxyTunnel.WsHandle handle;
        try {
            handle = tunnel.openWs(nodeId, path, query, headers, protocols, frame -> {
                String type = NodeJson.text(frame, "type");
                if (type == null) {
                    return;
                }
                switch (type) {
                    case "proxy.ws.open.ack" -> {
                        if (Boolean.FALSE.equals(frame.get("ok"))) {
                            closeQuietly(browser, new CloseStatus(1011, "upstream_rejected"));
                        }
                    }
                    case "proxy.ws.frame" -> {
                        try {
                            if (frame.get("text") != null) {
                                browser.sendMessage(new TextMessage(frame.get("text").toString()));
                            } else if (frame.get("dataBase64") != null) {
                                byte[] data = Base64.getDecoder().decode(
                                        frame.get("dataBase64").toString());
                                browser.sendMessage(new BinaryMessage(data));
                            }
                        } catch (Exception failure) {
                            closeQuietly(browser, CloseStatus.SERVER_ERROR);
                        }
                    }
                    case "proxy.ws.close" -> {
                        int code = frame.get("code") instanceof Number n ? n.intValue() : 1000;
                        String reason = NodeJson.text(frame, "reason");
                        closeQuietly(browser, new CloseStatus(code,
                                reason == null ? "" : reason));
                    }
                    case "proxy.ws.error" -> closeQuietly(browser, CloseStatus.SERVER_ERROR);
                    default -> {
                    }
                }
            });
        } catch (RuntimeException failure) {
            session.close(new CloseStatus(4001, "node_offline"));
            return;
        }
        session.getAttributes().put(HANDLE, handle);
    }

    @Override
    public void handleTextMessage(WebSocketSession session, TextMessage message) {
        NodeProxyTunnel.WsHandle handle =
                (NodeProxyTunnel.WsHandle) session.getAttributes().get(HANDLE);
        if (handle != null) {
            try {
                handle.sendText(message.getPayload());
            } catch (RuntimeException failure) {
                closeQuietly(session, CloseStatus.SERVER_ERROR);
            }
        }
    }

    @Override
    public void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        NodeProxyTunnel.WsHandle handle =
                (NodeProxyTunnel.WsHandle) session.getAttributes().get(HANDLE);
        if (handle != null) {
            try {
                handle.sendBinary(message.getPayload().array(), message.getPayload().remaining());
            } catch (RuntimeException failure) {
                closeQuietly(session, CloseStatus.SERVER_ERROR);
            }
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        NodeProxyTunnel.WsHandle handle =
                (NodeProxyTunnel.WsHandle) session.getAttributes().remove(HANDLE);
        if (handle != null) {
            handle.close(status.getCode(), status.getReason());
        }
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        NodeProxyTunnel.WsHandle handle =
                (NodeProxyTunnel.WsHandle) session.getAttributes().remove(HANDLE);
        if (handle != null) {
            handle.close(1011, "transport_error");
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            if (session.isOpen()) {
                session.close(status);
            }
        } catch (IOException ignored) {
        }
    }
}
