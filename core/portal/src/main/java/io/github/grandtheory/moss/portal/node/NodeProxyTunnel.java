package io.github.grandtheory.moss.portal.node;

import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

import org.springframework.stereotype.Component;

import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.harness.MossAssembly;

/** 节点 Front Door 与本机 DSH 之间的 proxy.* 隧道关联（HTTP/SSE 与 WS）。 */
@Component
public class NodeProxyTunnel {

    public sealed interface HttpEvent permits Start, Chunk, End, Error {
    }

    public record Start(int status, Map<String, String> headers) implements HttpEvent {
    }

    public record Chunk(byte[] data) implements HttpEvent {
    }

    public record End() implements HttpEvent {
    }

    public record Error(String code, String message) implements HttpEvent {
    }

    private static final HttpEvent END = new End();

    private final NodeConnectionPort connections;
    private final Map<String, HttpCall> httpCalls = new ConcurrentHashMap<>();
    private final Map<String, WsCall> wsCalls = new ConcurrentHashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public NodeProxyTunnel(MossAssembly assembly) {
        this.connections = assembly.nodeConnections();
    }

    NodeProxyTunnel(NodeConnectionPort connections) {
        this.connections = connections;
    }

    private static final class HttpCall {
        final String nodeId;
        final String reqId;
        final BlockingQueue<HttpEvent> events = new LinkedBlockingQueue<>();
        volatile boolean cancelled;

        HttpCall(String nodeId, String reqId) {
            this.nodeId = nodeId;
            this.reqId = reqId;
        }
    }

    public final class HttpHandle {
        private final HttpCall call;

        HttpHandle(HttpCall call) {
            this.call = call;
        }

        public String reqId() {
            return call.reqId;
        }

        public HttpEvent next(long timeoutMs) throws InterruptedException {
            return call.events.poll(timeoutMs, TimeUnit.MILLISECONDS);
        }

        public void cancel() {
            call.cancelled = true;
            httpCalls.remove(call.reqId, call);
            try {
                connections.send(call.nodeId, Map.of(
                        "type", "proxy.http.cancel", "reqId", call.reqId));
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static final class WsCall {
        final String nodeId;
        final Consumer<Map<String, Object>> listener;

        WsCall(String nodeId, Consumer<Map<String, Object>> listener) {
            this.nodeId = nodeId;
            this.listener = listener;
        }
    }

    public final class WsHandle {
        private final String nodeId;
        private final String streamId;

        WsHandle(String nodeId, String streamId) {
            this.nodeId = nodeId;
            this.streamId = streamId;
        }

        public String streamId() {
            return streamId;
        }

        public void sendText(String text) {
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "proxy.ws.frame");
            frame.put("streamId", streamId);
            frame.put("text", text);
            connections.send(nodeId, frame);
        }

        public void sendBinary(byte[] data, int length) {
            byte[] copy = java.util.Arrays.copyOf(data, length);
            Map<String, Object> frame = new LinkedHashMap<>();
            frame.put("type", "proxy.ws.frame");
            frame.put("streamId", streamId);
            frame.put("dataBase64", Base64.getEncoder().encodeToString(copy));
            frame.put("binary", true);
            connections.send(nodeId, frame);
        }

        public void close(int code, String reason) {
            wsCalls.remove(streamId);
            try {
                connections.send(nodeId, Map.of(
                        "type", "proxy.ws.close", "streamId", streamId,
                        "code", code, "reason", reason == null ? "" : reason));
            } catch (RuntimeException ignored) {
            }
        }
    }

    public HttpHandle openHttp(String nodeId, String method, String path, String query,
                               Map<String, String> headers, byte[] body) {
        if (!connections.isConnected(nodeId)) {
            throw new IllegalStateException("E_NODE_OFFLINE");
        }
        String reqId = "prx_" + UUID.randomUUID().toString().replace("-", "");
        HttpCall call = new HttpCall(nodeId, reqId);
        httpCalls.put(reqId, call);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "proxy.http.request");
        frame.put("reqId", reqId);
        frame.put("nodeId", nodeId);
        frame.put("method", method);
        frame.put("path", path);
        if (query != null && !query.isBlank()) {
            frame.put("query", query);
        }
        frame.put("headers", headers);
        if (body != null && body.length > 0) {
            frame.put("bodyBase64", Base64.getEncoder().encodeToString(body));
        }
        try {
            connections.send(nodeId, frame);
        } catch (RuntimeException failure) {
            httpCalls.remove(reqId, call);
            throw failure;
        }
        return new HttpHandle(call);
    }

    public WsHandle openWs(String nodeId, String path, String query, Map<String, String> headers,
                           List<String> subprotocols, Consumer<Map<String, Object>> listener) {
        if (!connections.isConnected(nodeId)) {
            throw new IllegalStateException("E_NODE_OFFLINE");
        }
        String streamId = "ws_" + UUID.randomUUID().toString().replace("-", "");
        wsCalls.put(streamId, new WsCall(nodeId, listener));
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "proxy.ws.open");
        frame.put("streamId", streamId);
        frame.put("nodeId", nodeId);
        frame.put("path", path);
        if (query != null && !query.isBlank()) {
            frame.put("query", query);
        }
        frame.put("headers", headers);
        if (subprotocols != null && !subprotocols.isEmpty()) {
            frame.put("subprotocols", subprotocols);
        }
        connections.send(nodeId, frame);
        return new WsHandle(nodeId, streamId);
    }

    public void onFrame(String nodeId, Map<String, Object> frame) {
        String type = NodeJson.text(frame, "type");
        if (type == null) {
            return;
        }
        if (type.startsWith("proxy.http.")) {
            String reqId = NodeJson.text(frame, "reqId");
            HttpCall call = reqId == null ? null : httpCalls.get(reqId);
            if (call == null) {
                return;
            }
            switch (type) {
                case "proxy.http.response.start" -> {
                    int status = frame.get("status") instanceof Number n
                            ? n.intValue() : 200;
                    Map<String, String> headers = stringMap(frame.get("headers"));
                    call.events.offer(new Start(status, headers));
                }
                case "proxy.http.response.chunk" -> {
                    byte[] data = bytes(frame);
                    if (data.length > 0) {
                        call.events.offer(new Chunk(data));
                    }
                }
                case "proxy.http.response.end" -> {
                    call.events.offer(END);
                    httpCalls.remove(reqId, call);
                }
                case "proxy.http.error" -> {
                    call.events.offer(new Error(
                            NodeJson.text(frame, "code") == null
                                    ? "E_INTERNAL" : NodeJson.text(frame, "code"),
                            NodeJson.text(frame, "message") == null
                                    ? "代理失败" : NodeJson.text(frame, "message")));
                    httpCalls.remove(reqId, call);
                }
                default -> {
                }
            }
            return;
        }
        if (type.startsWith("proxy.ws.")) {
            String streamId = NodeJson.text(frame, "streamId");
            WsCall call = streamId == null ? null : wsCalls.get(streamId);
            if (call == null) {
                return;
            }
            if ("proxy.ws.close".equals(type) || "proxy.ws.error".equals(type)) {
                wsCalls.remove(streamId);
            }
            try {
                call.listener.accept(frame);
            } catch (RuntimeException ignored) {
            }
        }
    }

    private static byte[] bytes(Map<String, Object> frame) {
        Object raw = frame.get("dataBase64");
        if (raw == null) {
            return new byte[0];
        }
        try {
            return Base64.getDecoder().decode(raw.toString());
        } catch (IllegalArgumentException invalid) {
            return new byte[0];
        }
    }

    private static Map<String, String> stringMap(Object value) {
        Map<String, String> result = new LinkedHashMap<>();
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    result.put(entry.getKey().toString(),
                            entry.getValue() == null ? "" : entry.getValue().toString());
                }
            }
        }
        return result;
    }
}
