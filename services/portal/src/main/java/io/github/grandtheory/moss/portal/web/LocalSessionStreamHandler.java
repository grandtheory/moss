package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import io.github.grandtheory.moss.application.LocalSessionService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.portal.security.MossOidcUser;
import tools.jackson.databind.json.JsonMapper;

/**
 * 本地会话长流 WebSocket 桥：浏览器经 Portal 同源 WebSocket 建立 follow / observe* 流。
 *
 * <p>浏览器对同源 HTTP/1.1 并发连接只有 6 条；本地会话长流若走 fetch，DSH recentViews
 * 保留的每个会话各占一条连接，浏览几个会话后 catalog/文件请求就会排队卡死。WebSocket
 * 不占 HTTP/1.1 连接池，因此本地会话流统一走本端点；失败/结束仍按原有 JSON 帧形状下发。
 */
@Component
public class LocalSessionStreamHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(LocalSessionStreamHandler.class);
    private static final String WS_SESSION = "moss.local.ws";
    private static final String STREAM_ID = "moss.local.streamId";
    private static final String LOCK = "moss.local.lock";
    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final LocalSessionService localSessions;

    public LocalSessionStreamHandler(LocalSessionService localSessions) {
        this.localSessions = localSessions;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) {
        session.getAttributes().put(WS_SESSION, new ConcurrentWebSocketSessionDecorator(
                session, 10_000, 1_048_576));
        session.getAttributes().put(LOCK, new Object());
    }

    @Override
    @SuppressWarnings("unchecked")
    protected void handleTextMessage(WebSocketSession session, TextMessage message) {
        WebSocketSession out = (WebSocketSession) session.getAttributes().get(WS_SESSION);
        Object lock = session.getAttributes().get(LOCK);
        if (out == null || lock == null) return;
        MossOidcUser user = (MossOidcUser) session.getAttributes().get(MossHandshakeInterceptor.USER);
        if (user == null) {
            sendLine(out, lock, errorLine("E_ACCESS_DENIED", "未登录"));
            closeQuietly(session);
            return;
        }
        if (session.getAttributes().get(STREAM_ID) != null) {
            sendLine(out, lock, errorLine("local-session/invalid-request", "每条连接只允许一条流"));
            closeQuietly(session);
            return;
        }
        Map<String, Object> body;
        try {
            body = MAPPER.readValue(message.getPayload(), Map.class);
        } catch (RuntimeException malformed) {
            sendLine(out, lock, errorLine("local-session/invalid-request", "流请求格式不合法"));
            closeQuietly(session);
            return;
        }
        String sessionId = text(body.get("sessionId"));
        String method = text(body.get("method"));
        if (method == null) method = "follow";
        Map<String, Object> payload = asMap(body.get("request"));
        if (sessionId == null) {
            sendLine(out, lock, errorLine("local-session/invalid-request", "缺少会话标识"));
            closeQuietly(session);
            return;
        }
        String tenantId = user.identity().tenant().tenantId();
        String principalId = user.identity().principal().principalId();
        try {
            localSessions.authorize(tenantId, principalId, sessionId);
        } catch (NodeException failure) {
            sendLine(out, lock, errorLine(failure.code(), failure.getMessage()));
            closeQuietly(session);
            return;
        }
        session.getAttributes().put("moss.local.sessionId", sessionId);
        String streamMethod = method;
        NodeFrameStreamSink sink = new NodeFrameStreamSink() {
            @Override
            public void onItem(Map<String, Object> frame) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("type", "frame");
                line.put("value", frame.get("value"));
                sendLine(out, lock, line);
            }

            @Override
            public void onError(Map<String, Object> frame) {
                Map<String, Object> error = new LinkedHashMap<>();
                error.put("code", frame.get("code") == null ? "E_LOCAL_DSH_DISCONNECTED"
                        : frame.get("code").toString());
                error.put("message", frame.get("message") == null
                        ? "与本地节点的连接中断。" : frame.get("message").toString());
                error.put("details", frame.get("details") instanceof Map<?, ?> map
                        ? map : Map.of());
                sendLine(out, lock, Map.of("type", "error", "error", error));
                closeQuietly(session);
            }

            @Override
            public void onEnd(Map<String, Object> frame) {
                sendLine(out, lock, Map.of("type", "end"));
                closeQuietly(session);
            }
        };
        try {
            String streamId = localSessions.openStream(tenantId, principalId, sessionId,
                    streamMethod, payload, sink);
            session.getAttributes().put(STREAM_ID, streamId);
            // 节点流可能在 openStream 返回前就结束并关闭了会话。
            if (!session.isOpen()) {
                localSessions.cancelStream(tenantId, principalId, sessionId, streamId);
            }
        } catch (NodeException failure) {
            sendLine(out, lock, errorLine(failure.code(), failure.getMessage()));
            closeQuietly(session);
        } catch (RuntimeException failure) {
            log.warn("moss local session stream open failed session={}", sessionId, failure);
            sendLine(out, lock, errorLine("local-session/error", "本地会话流打开失败"));
            closeQuietly(session);
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        cancel(session);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        cancel(session);
        closeQuietly(session);
    }

    private void cancel(WebSocketSession session) {
        Object streamId = session.getAttributes().remove(STREAM_ID);
        if (streamId == null) return;
        MossOidcUser user = (MossOidcUser) session.getAttributes().get(MossHandshakeInterceptor.USER);
        if (user == null) return;
        // sessionId 只用于 authorize/cancel 路径；cancelStream 需要它。记录在属性里。
        Object sessionId = session.getAttributes().get("moss.local.sessionId");
        if (sessionId == null) return;
        try {
            localSessions.cancelStream(user.identity().tenant().tenantId(),
                    user.identity().principal().principalId(),
                    sessionId.toString(), streamId.toString());
        } catch (RuntimeException ignored) {
            // 会话已删除/节点断开时取消流失败无需上报。
        }
    }

    private static void sendLine(WebSocketSession session, Object lock, Map<String, Object> line) {
        synchronized (lock) {
            if (!session.isOpen()) return;
            try {
                session.sendMessage(new TextMessage(MAPPER.writeValueAsString(line)));
            } catch (IOException | RuntimeException ignored) {
                // 浏览器已断开；关闭钩子会取消节点流。
            }
        }
    }

    private static Map<String, Object> errorLine(String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("details", Map.of());
        Map<String, Object> line = new LinkedHashMap<>();
        line.put("type", "error");
        line.put("error", error);
        return line;
    }

    private static void closeQuietly(WebSocketSession session) {
        try {
            if (session.isOpen()) session.close(CloseStatus.NORMAL);
        } catch (IOException ignored) {
            // 已关闭。
        }
    }

    private static String text(Object value) {
        if (value == null) return null;
        String text = value.toString();
        return text.isBlank() ? null : text;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>();
    }
}
