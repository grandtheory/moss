package io.github.grandtheory.moss.projectagent.gateway;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;

import io.github.grandtheory.moss.projectagent.api.JsonSupport;

/** java.net.http.WebSocket 出站实现：仅文本帧 + Authorization Bearer 头。 */
public final class JdkWebSocketTransport implements GatewayTransport {

    private final HttpClient httpClient;
    private final Object lock = new Object();
    private Connection current;
    private long sequence;

    public JdkWebSocketTransport() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build());
    }

    JdkWebSocketTransport(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public void connect(URI uri, String bearerToken, Listener listener) {
        Connection connection;
        Connection previous;
        synchronized (lock) {
            sequence++;
            connection = new Connection(sequence, listener);
            previous = current;
            current = connection;
        }
        if (previous != null) {
            closeSocket(previous, 1000, "RECONNECT");
        }
        httpClient.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + bearerToken)
                .buildAsync(uri, new ListenerImpl(connection))
                .whenComplete((socket, failure) -> {
                    if (failure != null) {
                        connection.listener.onError(failure);
                        return;
                    }
                    synchronized (lock) {
                        if (current != connection) {
                            closeSocket(connection, 1000, "STALE");
                            return;
                        }
                        connection.socket = socket;
                    }
                });
    }

    @Override
    public void sendText(String text) {
        Connection connection;
        synchronized (lock) {
            connection = current;
        }
        if (connection == null) {
            throw new IllegalStateException("WebSocket 未连接");
        }
        String json = text;
        WebSocket socket;
        synchronized (connection.sendLock) {
            socket = connection.socket;
            if (socket == null || socket.isOutputClosed()) {
                throw new IllegalStateException("WebSocket 未打开");
            }
            try {
                socket.sendText(json, true).get(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("WebSocket 发送被中断", interrupted);
            } catch (Exception failure) {
                throw new IllegalStateException("WebSocket 发送失败", failure);
            }
        }
    }

    @Override
    public void close(int code, String reason) {
        Connection connection;
        synchronized (lock) {
            connection = current;
            current = null;
        }
        if (connection != null) {
            closeSocket(connection, code, reason);
        }
    }

    private static void closeSocket(Connection connection, int code, String reason) {
        synchronized (connection.sendLock) {
            WebSocket socket = connection.socket;
            if (socket == null) {
                return;
            }
            try {
                socket.sendClose(code, reason).get(2, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                try {
                    socket.abort();
                } catch (RuntimeException alsoIgnored) {
                    // connection already closed
                }
            }
        }
    }

    private final class ListenerImpl implements WebSocket.Listener {
        private final Connection connection;

        ListenerImpl(Connection connection) {
            this.connection = connection;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            synchronized (lock) {
                if (current != connection || connection.socket == null) {
                    // socket future 尚未完成时保持引用，完成后会复用同一 socket；
                    // 若已不是当前连接则关闭。
                    if (current == connection) {
                        connection.socket = webSocket;
                    } else {
                        webSocket.abort();
                        return;
                    }
                }
            }
            connection.listener.onOpen();
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            int fragmentBytes = data == null ? 0
                    : data.toString().getBytes(StandardCharsets.UTF_8).length;
            if (connection.bufferBytes + fragmentBytes > GatewayClient.MAX_FRAME_BYTES) {
                connection.buffer.setLength(0);
                connection.bufferBytes = 0;
                webSocket.abort();
                if (isCurrent(connection)) {
                    connection.listener.onError(
                            new IllegalArgumentException("inbound frame exceeds max size"));
                }
                return null;
            }
            if (data != null) {
                connection.buffer.append(data);
                connection.bufferBytes += fragmentBytes;
            }
            if (last) {
                String text = connection.buffer.toString();
                connection.buffer.setLength(0);
                connection.bufferBytes = 0;
                Map<String, Object> frame;
                try {
                    frame = JsonSupport.parseObject(text);
                } catch (RuntimeException invalid) {
                    connection.listener.onError(
                            new IllegalArgumentException("invalid JSON frame", invalid));
                    webSocket.request(1);
                    return null;
                }
                if (frame == null) {
                    connection.listener.onError(
                            new IllegalArgumentException("frame must be JSON object"));
                } else {
                    connection.listener.onFrame(frame);
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (isCurrent(connection)) {
                connection.listener.onClosed(statusCode, reason);
            }
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            if (isCurrent(connection)) {
                connection.listener.onError(error);
            }
        }

        private boolean isCurrent(Connection target) {
            synchronized (lock) {
                return current == target;
            }
        }
    }

    private static final class Connection {
        final long id;
        final GatewayTransport.Listener listener;
        final StringBuilder buffer = new StringBuilder();
        long bufferBytes;
        final Object sendLock = new Object();
        volatile WebSocket socket;

        Connection(long id, GatewayTransport.Listener listener) {
            this.id = id;
            this.listener = listener;
        }
    }
}
