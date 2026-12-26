package io.github.grandtheory.moss.portal.node;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

/** Spring WebSocket 入口：`/node-gateway`（节点出站 WSS）。 */
@Component
public class NodeGatewayHandler extends TextWebSocketHandler {

    private final NodeGatewayService service;

    public NodeGatewayHandler(NodeGatewayService service) {
        this.service = service;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        service.onOpen(session);
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        service.onText(session, message.getPayload());
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        service.onClose(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        service.onClose(session);
    }
}
