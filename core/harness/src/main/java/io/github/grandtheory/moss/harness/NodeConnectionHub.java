package io.github.grandtheory.moss.harness;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import io.github.grandtheory.moss.application.NodeCommandException;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.application.port.NodeStreamSink;
import io.github.grandtheory.moss.application.port.NodeTransport;

/** 运行中节点连接注册表与请求/流关联；由 Portal Node Gateway attach/detach。 */
public final class NodeConnectionHub implements NodeConnectionPort {

    private static final class Connection {
        final String nodeId;
        final NodeTransport transport;
        final Map<String, CompletableFuture<Map<String, Object>>> pending = new ConcurrentHashMap<>();
        final Map<String, StreamEntry> streams = new ConcurrentHashMap<>();
        final Map<String, FrameStream> frameStreams = new ConcurrentHashMap<>();

        Connection(String nodeId, NodeTransport transport) {
            this.nodeId = nodeId;
            this.transport = transport;
        }

        void failAll(String code, String message) {
            NodeCommandException failure = new NodeCommandException(code, message);
            pending.values().forEach(f -> f.completeExceptionally(failure));
            pending.clear();
            streams.values().forEach(s -> {
                s.failed = true;
                s.done.complete(null);
                try {
                    s.sink.onError(code, message);
                } catch (RuntimeException ignored) {
                }
            });
            streams.clear();
            frameStreams.values().forEach(f -> {
                f.failed = true;
                f.done.complete(null);
                try {
                    f.sink.onError(Map.of("code", code, "message", message == null ? code : message));
                } catch (RuntimeException ignored) {
                }
            });
            frameStreams.clear();
        }
    }

    private static final class StreamEntry {
        final NodeStreamSink sink;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile boolean ended;
        volatile boolean failed;

        StreamEntry(NodeStreamSink sink) {
            this.sink = sink;
        }
    }

    private static final class FrameStream {
        final NodeFrameStreamSink sink;
        final String cancelType;
        final CompletableFuture<Void> done = new CompletableFuture<>();
        volatile boolean ended;
        volatile boolean failed;

        FrameStream(NodeFrameStreamSink sink, String cancelType) {
            this.sink = sink;
            this.cancelType = cancelType;
        }
    }

    private final Map<String, Connection> connections = new ConcurrentHashMap<>();

    public void attach(String nodeId, NodeTransport transport) {
        Connection next = new Connection(nodeId, transport);
        Connection previous = connections.put(nodeId, next);
        if (previous != null) {
            try {
                previous.transport.close(4004, "replaced");
            } catch (RuntimeException ignored) {
            }
            previous.failAll("E_NODE_RECONNECTED", "连接已被新连接替换");
        }
    }

    public void detach(String nodeId, NodeTransport transport) {
        Connection current = connections.get(nodeId);
        if (current != null && current.transport == transport) {
            connections.remove(nodeId, current);
            current.failAll(NodeCommandException.OFFLINE, "节点连接已断开");
        }
    }

    public boolean hasConnection(String nodeId) {
        return connections.containsKey(nodeId);
    }

    @Override
    public boolean isConnected(String nodeId) {
        return connections.containsKey(nodeId);
    }

    @Override
    public void send(String nodeId, Map<String, Object> frame) {
        Connection connection = require(nodeId);
        connection.transport.send(frame);
    }

    @Override
    public Map<String, Object> request(String nodeId, Map<String, Object> frame, Duration timeout) {
        Connection connection = require(nodeId);
        String requestId = String.valueOf(frame.getOrDefault("requestId", "req_" + UUID.randomUUID()));
        Map<String, Object> outgoing = new LinkedHashMap<>(frame);
        outgoing.put("requestId", requestId);
        CompletableFuture<Map<String, Object>> future = new CompletableFuture<>();
        connection.pending.put(requestId, future);
        try {
            connection.transport.send(outgoing);
            return future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timedOut) {
            connection.pending.remove(requestId);
            throw new NodeCommandException(NodeCommandException.TIMEOUT, "节点请求超时: " + requestId);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            connection.pending.remove(requestId);
            throw new NodeCommandException(NodeCommandException.TIMEOUT, "节点请求被中断");
        } catch (ExecutionException execution) {
            Throwable cause = execution.getCause();
            if (cause instanceof NodeCommandException node) {
                throw node;
            }
            throw new NodeCommandException(NodeCommandException.PROTOCOL,
                    cause == null ? "节点请求失败" : cause.getMessage());
        } catch (RuntimeException failure) {
            connection.pending.remove(requestId);
            throw failure;
        }
    }

    @Override
    public String openStream(String nodeId, Map<String, Object> frame, NodeStreamSink sink,
                             Duration timeout) {
        Connection connection = require(nodeId);
        String requestId = String.valueOf(frame.getOrDefault("requestId", "str_" + UUID.randomUUID()));
        Map<String, Object> outgoing = new LinkedHashMap<>(frame);
        outgoing.put("requestId", requestId);
        StreamEntry entry = new StreamEntry(sink);
        connection.streams.put(requestId, entry);
        try {
            connection.transport.send(outgoing);
            Thread.startVirtualThread(() -> {
                try {
                    entry.done.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                } catch (TimeoutException timeoutFailure) {
                    if (!entry.ended && !entry.failed) {
                        entry.failed = true;
                        connection.streams.remove(requestId, entry);
                        sendCancel(nodeId, requestId);
                        try {
                            sink.onError(NodeCommandException.TIMEOUT, "节点流超时");
                        } catch (RuntimeException ignored) {
                        }
                    }
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                } catch (ExecutionException ignored) {
                }
            });
        } catch (RuntimeException failure) {
            connection.streams.remove(requestId, entry);
            throw failure;
        }
        return requestId;
    }

    private void sendCancel(String nodeId, String requestId) {
        Connection connection = connections.get(nodeId);
        if (connection != null) {
            try {
                connection.transport.send(Map.of(
                        "type", "file.download.cancel", "requestId", requestId));
            } catch (RuntimeException ignored) {
            }
        }
    }

    @Override
    public void cancelStream(String nodeId, String requestId) {
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return;
        }
        StreamEntry entry = connection.streams.remove(requestId);
        if (entry != null) {
            entry.failed = true;
            entry.done.complete(null);
            sendCancel(nodeId, requestId);
        }
    }

    @Override
    public String openEventStream(String nodeId, Map<String, Object> frame,
                                  NodeFrameStreamSink sink, Duration timeout) {
        Connection connection = require(nodeId);
        String streamId = String.valueOf(frame.getOrDefault("streamId", "str_" + UUID.randomUUID()));
        Map<String, Object> outgoing = new LinkedHashMap<>(frame);
        outgoing.put("streamId", streamId);
        String openType = String.valueOf(outgoing.getOrDefault("type", ""));
        String cancelType = openType.startsWith("local.session.stream.")
                ? "local.session.stream.cancel" : "local.file.cancel";
        FrameStream entry = new FrameStream(sink, cancelType);
        connection.frameStreams.put(streamId, entry);
        try {
            connection.transport.send(outgoing);
            if (timeout != null && !timeout.isZero() && !timeout.isNegative()) {
                Thread.startVirtualThread(() -> {
                    try {
                        entry.done.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
                    } catch (TimeoutException timeoutFailure) {
                        if (!entry.ended && !entry.failed) {
                            entry.failed = true;
                            connection.frameStreams.remove(streamId, entry);
                            sendCancelFrame(nodeId, connection, cancelType, streamId);
                            try {
                                sink.onError(Map.of("code", NodeCommandException.TIMEOUT,
                                        "message", "节点流超时"));
                            } catch (RuntimeException ignored) {
                            }
                        }
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    } catch (ExecutionException ignored) {
                    }
                });
            }
        } catch (RuntimeException failure) {
            connection.frameStreams.remove(streamId, entry);
            throw failure;
        }
        return streamId;
    }

    private void sendCancelFrame(String nodeId, Connection connection, String cancelType,
                                 String streamId) {
        if (connection == null) {
            return;
        }
        try {
            connection.transport.send(Map.of("type", cancelType, "streamId", streamId));
        } catch (RuntimeException ignored) {
        }
    }

    @Override
    public void cancelEventStream(String nodeId, String streamId) {
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return;
        }
        FrameStream entry = connection.frameStreams.remove(streamId);
        if (entry != null) {
            entry.failed = true;
            entry.done.complete(null);
            sendCancelFrame(nodeId, connection, entry.cancelType, streamId);
        }
    }

    /** Gateway 收到命名帧流事件时调用（local.session.stream.* / local.file.chunk/end/error）。 */
    public boolean onEventStreamFrame(String nodeId, Map<String, Object> frame) {
        String streamId = frame.get("streamId") == null ? null : frame.get("streamId").toString();
        if (streamId == null) {
            return false;
        }
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return false;
        }
        FrameStream entry = connection.frameStreams.get(streamId);
        if (entry == null || entry.failed || entry.ended) {
            return false;
        }
        String type = String.valueOf(frame.getOrDefault("type", ""));
        try {
            if (type.endsWith(".item") || "local.file.chunk".equals(type)) {
                entry.sink.onItem(frame);
                return true;
            }
            if (type.endsWith(".error")) {
                connection.frameStreams.remove(streamId, entry);
                entry.failed = true;
                entry.done.complete(null);
                entry.sink.onError(frame);
                return true;
            }
            if (type.endsWith(".end")) {
                connection.frameStreams.remove(streamId, entry);
                entry.ended = true;
                entry.done.complete(null);
                entry.sink.onEnd(frame);
                return true;
            }
        } catch (RuntimeException failure) {
            connection.frameStreams.remove(streamId, entry);
            entry.failed = true;
            entry.done.complete(null);
            sendCancelFrame(nodeId, connection, entry.cancelType, streamId);
        }
        return false;
    }

    @Override
    public void disconnect(String nodeId, int code, String reason) {
        Connection connection = connections.remove(nodeId);
        if (connection != null) {
            try {
                connection.transport.close(code, reason);
            } catch (RuntimeException ignored) {
            }
            connection.failAll(NodeCommandException.OFFLINE, reason);
        }
    }

    /** Gateway 收到节点响应帧时调用；只处理 requestId 关联的 *.result / error。 */
    public boolean completeResponse(String nodeId, Map<String, Object> frame) {
        Object type = frame.get("type");
        Object requestId = frame.get("requestId");
        if (requestId == null) {
            return false;
        }
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return false;
        }
        if ("error".equals(type) || (type instanceof String s && s.endsWith(".error"))) {
            CompletableFuture<Map<String, Object>> future = connection.pending.remove(requestId.toString());
            if (future != null) {
                String code = frame.get("code") != null ? frame.get("code").toString()
                        : frame.get("errorCode") != null ? frame.get("errorCode").toString()
                        : "E_INTERNAL";
                String message = frame.get("message") == null ? code : frame.get("message").toString();
                future.completeExceptionally(new NodeCommandException(code, message));
                return true;
            }
            return false;
        }
        if (type instanceof String s && s.endsWith(".result")) {
            CompletableFuture<Map<String, Object>> future = connection.pending.remove(requestId.toString());
            if (future != null) {
                future.complete(frame);
                return true;
            }
        }
        return false;
    }

    public boolean onStreamChunk(String nodeId, Map<String, Object> frame) {
        String requestId = String.valueOf(frame.get("requestId"));
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return false;
        }
        StreamEntry entry = connection.streams.get(requestId);
        if (entry == null || entry.failed) {
            return false;
        }
        byte[] data = frame.get("data") instanceof byte[] bytes ? bytes : new byte[0];
        try {
            entry.sink.onChunk(data);
        } catch (RuntimeException failure) {
            entry.failed = true;
            connection.streams.remove(requestId, entry);
            entry.done.complete(null);
            sendCancel(nodeId, requestId);
        }
        if (Boolean.TRUE.equals(frame.get("last"))) {
            return onStreamEnd(nodeId, frame);
        }
        return true;
    }

    public boolean onStreamEnd(String nodeId, Map<String, Object> frame) {
        String requestId = String.valueOf(frame.get("requestId"));
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return false;
        }
        StreamEntry entry = connection.streams.remove(requestId);
        if (entry == null || entry.failed || entry.ended) {
            return false;
        }
        entry.ended = true;
        entry.done.complete(null);
        long size = frame.get("size") instanceof Number number ? number.longValue() : -1L;
        entry.sink.onEnd(size);
        return true;
    }

    public boolean onStreamError(String nodeId, Map<String, Object> frame) {
        String requestId = String.valueOf(frame.get("requestId"));
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            return false;
        }
        StreamEntry entry = connection.streams.remove(requestId);
        if (entry == null || entry.failed || entry.ended) {
            return false;
        }
        entry.failed = true;
        entry.done.complete(null);
        String code = frame.get("code") == null ? "E_INTERNAL" : frame.get("code").toString();
        String message = frame.get("message") == null ? code : frame.get("message").toString();
        entry.sink.onError(code, message);
        return true;
    }

    private Connection require(String nodeId) {
        Connection connection = connections.get(nodeId);
        if (connection == null) {
            throw new NodeCommandException(NodeCommandException.OFFLINE, "节点不在线: " + nodeId);
        }
        return connection;
    }
}
