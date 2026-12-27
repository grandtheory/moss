package io.github.grandtheory.moss.portal.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.CompletionException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.BinaryMessage;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.ConcurrentWebSocketSessionDecorator;
import org.springframework.web.socket.handler.TextWebSocketHandler;

import io.github.grandtheory.moss.portal.host.HostManager;
import io.github.grandtheory.moss.portal.host.HostNotReadyException;
import io.github.grandtheory.moss.portal.host.ProxyTarget;

/** 浏览器 `/api/remote.mux` ↔ Host `/api/remote.mux` 的双向桥。 */
@Component
public class MossWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(MossWebSocketHandler.class);
    private static final String BROWSER = "moss.browser";
    private static final String UPSTREAM = "moss.upstream";

    private final HostManager hosts;
    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    public MossWebSocketHandler(HostManager hosts) {
        this.hosts = hosts;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws Exception {
        String principalId = (String) session.getAttributes().get(
                MossHandshakeInterceptor.PRINCIPAL_ID);
        ProxyTarget host;
        try {
            host = hosts.requireReady(principalId);
        } catch (HostNotReadyException notReady) {
            session.close(CloseStatus.GOING_AWAY);
            return;
        }
        WebSocketSession browser = new ConcurrentWebSocketSessionDecorator(
                session, 10_000, 1_048_576);
        session.getAttributes().put(BROWSER, browser);
        session.getAttributes().put("moss.host", host);
        session.getAttributes().put("moss.principalId", principalId);

        WebSocket.Listener listener = new UpstreamListener(session, browser, principalId);
        WebSocket upstream;
        try {
            upstream = client.newWebSocketBuilder()
                    .header("Cookie", host.cookies().cookieHeader())
                    .header("Origin", host.baseUrl())
                    .buildAsync(
                            URI.create(host.baseUrl().replaceFirst("^http", "ws")
                                    + "/api/remote.mux"),
                            listener)
                    .join();
        } catch (RuntimeException failure) {
            log.warn("moss portal websocket upstream failed principal={}", principalId, failure);
            session.close(CloseStatus.SERVER_ERROR);
            return;
        }
        if (!session.isOpen()) {
            // 浏览器在 buildAsync 期间已经断开：不要留下上游连接。
            upstream.abort();
            return;
        }
        session.getAttributes().put(UPSTREAM, upstream);
        hosts.registerSocket(principalId, session);
        if (!session.isOpen()) {
            upstream.abort();
            hosts.unregisterSocket(principalId, session);
            session.getAttributes().remove(UPSTREAM);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message)
            throws Exception {
        WebSocket upstream = (WebSocket) session.getAttributes().get(UPSTREAM);
        if (upstream == null) {
            session.close(CloseStatus.GOING_AWAY);
            return;
        }
        try {
            upstream.sendText(message.getPayload(), true).join();
            touch(session);
        } catch (CompletionException failure) {
            session.close(CloseStatus.SERVER_ERROR);
        }
    }

    @Override
    protected void handleBinaryMessage(WebSocketSession session, BinaryMessage message) {
        WebSocket upstream = (WebSocket) session.getAttributes().get(UPSTREAM);
        if (upstream == null) {
            closeQuietly(session, CloseStatus.GOING_AWAY);
            return;
        }
        try {
            upstream.sendBinary(message.getPayload(), true).join();
            touch(session);
        } catch (CompletionException failure) {
            closeQuietly(session, CloseStatus.SERVER_ERROR);
        }
    }

    private static void closeQuietly(WebSocketSession session, CloseStatus status) {
        try {
            session.close(status);
        } catch (IOException ignored) {
            // 已经关闭。
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        WebSocket upstream = (WebSocket) session.getAttributes().get(UPSTREAM);
        if (upstream != null) {
            upstream.sendClose(WebSocket.NORMAL_CLOSURE, "").exceptionally(ignored -> null);
        }
        String principalId = (String) session.getAttributes().get("moss.principalId");
        if (principalId != null) {
            hosts.unregisterSocket(principalId, session);
        }
        session.getAttributes().remove(UPSTREAM);
        session.getAttributes().remove(BROWSER);
    }

    @Override
    public void handleTransportError(WebSocketSession session, Throwable exception) {
        try {
            session.close(CloseStatus.SERVER_ERROR);
        } catch (IOException ignored) {
            // 已经关闭。
        }
    }

    private void touch(WebSocketSession session) {
        String principalId = (String) session.getAttributes().get("moss.principalId");
        if (principalId != null) {
            hosts.touch(principalId);
        }
    }

    private final class UpstreamListener implements WebSocket.Listener {

        private final WebSocketSession session;
        private final WebSocketSession browser;
        private final String principalId;
        private final StringBuilder text = new StringBuilder();
        private final ByteArrayOutputStream binary = new ByteArrayOutputStream();

        private UpstreamListener(
                WebSocketSession session, WebSocketSession browser, String principalId) {
            this.session = session;
            this.browser = browser;
            this.principalId = principalId;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(
                WebSocket webSocket, CharSequence data, boolean last) {
            text.append(data);
            if (last) {
                String payload = text.toString();
                text.setLength(0);
                try {
                    browser.sendMessage(new TextMessage(payload));
                    hosts.touch(principalId);
                } catch (IOException failure) {
                    webSocket.abort();
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onBinary(
                WebSocket webSocket, ByteBuffer data, boolean last) {
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            binary.writeBytes(chunk);
            if (last) {
                try {
                    browser.sendMessage(new BinaryMessage(binary.toByteArray()));
                    hosts.touch(principalId);
                } catch (IOException failure) {
                    webSocket.abort();
                } finally {
                    binary.reset();
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPing(WebSocket webSocket, ByteBuffer message) {
            webSocket.sendPong(message).exceptionally(ignored -> null);
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onPong(WebSocket webSocket, ByteBuffer message) {
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            CloseStatus close = statusCode == WebSocket.NORMAL_CLOSURE
                    ? CloseStatus.NORMAL : CloseStatus.GOING_AWAY;
            try {
                browser.close(close);
            } catch (IOException ignored) {
                // 浏览器可能已经关闭。
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.debug("moss portal websocket upstream error principal={}", principalId, error);
            try {
                browser.close(CloseStatus.SERVER_ERROR);
            } catch (IOException ignored) {
                // 已经关闭。
            }
        }
    }
}
