package io.github.grandtheory.moss.portal.web;

import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.PongMessage;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import io.github.grandtheory.moss.portal.node.NodeAwareHandshakeInterceptor;
import io.github.grandtheory.moss.portal.node.NodeFrontDoorWebSocketHandler;

/** `/api/remote.mux` 按握手属性分流到母体 Host 桥或节点 Front Door。 */
@Component
public class MossRemoteMuxHandler extends TextWebSocketHandler {

    private final MossWebSocketHandler parent;
    private final NodeFrontDoorWebSocketHandler node;

    public MossRemoteMuxHandler(MossWebSocketHandler parent,
                                NodeFrontDoorWebSocketHandler node) {
        this.parent = parent;
        this.node = node;
    }

    private boolean isNode(WebSocketSession session) {
        return session.getAttributes().containsKey(NodeAwareHandshakeInterceptor.NODE_VIEW);
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        if (isNode(session)) {
            node.afterConnectionEstablished(session);
        } else {
            parent.afterConnectionEstablished(session);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message)
            throws Exception {
        if (isNode(session)) {
            node.handleTextMessage(session, message);
        } else {
            parent.handleTextMessage(session, message);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        if (isNode(session)) {
            node.handleBinaryMessage(session, message);
        } else {
            parent.handleBinaryMessage(session, message);
        }
    }

    @Override
    protected void handlePongMessage(WebSocketSession session, PongMessage message) {
        // 两端都不依赖 pong。
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        if (isNode(session)) {
            node.handleTransportError(session, exception);
        } else {
            parent.handleTransportError(session, exception);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        if (isNode(session)) {
            node.afterConnectionClosed(session, status);
        } else {
            parent.afterConnectionClosed(session, status);
        }
    }
}
