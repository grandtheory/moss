package io.github.grandtheory.moss.projectagent.health;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import io.github.grandtheory.moss.projectagent.api.JsonSupport;
import io.github.grandtheory.moss.projectagent.gateway.GatewayClient;

/** 回环健康端点：GET /healthz；不返回凭据、模型 key 或内部路径。 */
public final class HealthServer implements AutoCloseable {

    private final String agentId;
    private final int requestedPort;
    private final BooleanSupplier storesOk;
    private final GatewayClient client;
    private final BooleanSupplier closing;
    private final Instant startedAt;
    private final AtomicBoolean started = new AtomicBoolean();
    private volatile HttpServer server;
    private volatile java.util.concurrent.ExecutorService executor;

    public HealthServer(String agentId, int port, BooleanSupplier storesOk,
                        GatewayClient client, BooleanSupplier closing, Instant startedAt) {
        this.agentId = agentId;
        this.requestedPort = port;
        this.storesOk = storesOk;
        this.client = client;
        this.closing = closing;
        this.startedAt = startedAt;
    }

    public void start() throws IOException {
        if (!started.compareAndSet(false, true)) {
            return;
        }
        HttpServer created = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), requestedPort), 0);
        created.createContext("/healthz", this::handleHealth);
        created.createContext("/", this::handleNotFound);
        java.util.concurrent.ExecutorService pool =
                Executors.newVirtualThreadPerTaskExecutor();
        this.executor = pool;
        created.setExecutor(pool);
        created.start();
        this.server = created;
    }

    public int boundPort() {
        HttpServer current = server;
        return current == null ? -1 : current.getAddress().getPort();
    }

    private void handleHealth(HttpExchange exchange) throws IOException {
        if (!"/healthz".equals(exchange.getRequestURI().getPath())) {
            respond(exchange, 404, Map.of("error", "not found"));
            return;
        }
        if (!"GET".equalsIgnoreCase(exchange.getRequestMethod())) {
            respond(exchange, 405, Map.of("error", "method not allowed"));
            return;
        }
        boolean stores = false;
        try {
            stores = storesOk.getAsBoolean();
        } catch (RuntimeException ignored) {
            stores = false;
        }
        boolean isClosing = closing.getAsBoolean();
        boolean down = isClosing || !stores;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", down ? "DOWN" : "UP");
        body.put("agentId", agentId);
        body.put("gatewayConnected", client.isEstablished());
        body.put("connectionId", client.connectionId());
        body.put("epoch", client.epoch());
        body.put("storesOk", stores);
        body.put("startedAt", startedAt.toString());
        respond(exchange, down ? 503 : 200, body);
    }

    private void handleNotFound(HttpExchange exchange) throws IOException {
        respond(exchange, 404, Map.of("error", "not found"));
    }

    private static void respond(HttpExchange exchange, int status, Map<String, Object> body)
            throws IOException {
        byte[] bytes = JsonSupport.toJson(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    @Override
    public void close() {
        HttpServer current = server;
        server = null;
        if (current != null) {
            current.stop(0);
        }
        java.util.concurrent.ExecutorService pool = executor;
        executor = null;
        if (pool != null) {
            pool.shutdownNow();
        }
    }
}
