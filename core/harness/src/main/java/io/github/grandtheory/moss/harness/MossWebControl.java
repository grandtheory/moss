package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.TenancyAccessException;

/**
 * Moss Web Control：Node Web Host 使用的回环内部端点。
 *
 * <p>只绑 {@code 127.0.0.1}，用进程级 service token 认证；浏览器从不接触它。
 * 单 Principal、单当前会话：{@code enter} 建立归属链，{@code session/new} 结束旧会话
 * 再进入，{@code prompt} 直接跑 {@link MossServer#submit}。
 *
 * <p>首期 {@code prompt} 是阻塞的；Node 侧立即回 {@code accepted}，完成后把最终
 * assistant 消息推给浏览器。
 */
public final class MossWebControl implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MossWebControl.class);
    private static final int MAX_BODY = 64 * 1024;

    private final MossServer server;
    private final String tenantId;
    private final String provider;
    private final String accountId;
    private final String displayName;
    private final String serviceToken;
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final AtomicReference<TenancyContext> context = new AtomicReference<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Object entering = new Object();

    private HttpServer http;
    private ExecutorService executor;

    /**
     * @param server - 已启动的 Moss 宿主
     * @param tenantId - 固定租户
     * @param provider - Principal 来源（配置的 account provider）
     * @param accountId - Principal externalId
     * @param displayName - 浏览器入口展示名
     * @param serviceToken - Node 持有的进程级 token
     */
    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken) {
        this.server = server;
        this.tenantId = tenantId;
        this.provider = provider;
        this.accountId = accountId;
        this.displayName = displayName;
        this.serviceToken = serviceToken;
    }

    public synchronized void start() throws IOException {
        if (http != null) {
            return;
        }
        HttpServer created = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        created.setExecutor(executor);
        created.createContext("/moss/web/", this::handle);
        created.start();
        http = created;
    }

    String baseUrl() {
        HttpServer current = http;
        return current == null ? null
                : "http://127.0.0.1:" + current.getAddress().getPort();
    }

    /** 测试用：尚未 enter 时为 null。 */
    TenancyContext context() {
        return context.get();
    }

    @Override
    public synchronized void close() {
        if (http != null) {
            http.stop(0);
            http = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            log.debug("moss web control {} {}", exchange.getRequestMethod(),
                    exchange.getRequestURI().getPath());
            if (!authorized(exchange)) {
                error(exchange, 401, "E_UNAUTHORIZED");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            switch (path) {
                case "/moss/web/enter" -> enter(exchange);
                case "/moss/web/session" -> session(exchange);
                case "/moss/web/session/new" -> newSession(exchange);
                case "/moss/web/prompt" -> prompt(exchange);
                case "/moss/web/cancel" -> cancel(exchange);
                case "/moss/web/health" -> health(exchange);
                default -> error(exchange, 404, "E_NOT_FOUND");
            }
        } catch (TenancyAccessException failure) {
            error(exchange, 403, "E_ACCESS_DENIED");
        } catch (IllegalStateException failure) {
            error(exchange, 503, "E_UNAVAILABLE");
        } catch (IllegalArgumentException failure) {
            error(exchange, 400, "E_BAD_REQUEST");
        } catch (RuntimeException failure) {
            log.error("moss web control failed: {}", exchange.getRequestURI(), failure);
            error(exchange, 500, "E_INTERNAL");
        } finally {
            exchange.close();
        }
    }

    private void enter(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        TenancyContext current = ensureEntered();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("tenantId", current.tenant().tenantId());
        body.put("principalId", current.principal().principalId());
        body.put("sessionId", current.session().sessionId());
        body.put("displayName", current.principal().displayName());
        json(exchange, 200, body);
    }

    private void session(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        TenancyContext current = ensureEntered();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("sessionId", current.session().sessionId());
        body.put("title", "Moss 会话");
        body.put("updatedAt", current.session().lastActiveAt().toString());
        json(exchange, 200, body);
    }

    private void newSession(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (running.get()) {
            error(exchange, 409, "E_TURN_IN_PROGRESS");
            return;
        }
        String sessionId;
        synchronized (entering) {
            TenancyContext current = ensureEntered();
            server.endSession(current);
            context.set(null);
            sessionId = ensureEntered().session().sessionId();
        }
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("sessionId", sessionId);
        json(exchange, 200, body);
    }

    private void prompt(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String text = text(request, "text");
        if (text == null || text.isBlank()) {
            error(exchange, 400, "E_EMPTY_PROMPT");
            return;
        }
        if (!running.compareAndSet(false, true)) {
            error(exchange, 409, "E_TURN_IN_PROGRESS");
            return;
        }
        try {
            TenancyContext current = ensureEntered();
            TurnResult result = server.submit(current, text);
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("status", result.status().name());
            if (result.error() != null && !result.error().isBlank()) {
                response.put("error", result.error());
            }
            response.put("finalText", result.finalText());
            ObjectNode usage = response.putObject("usage");
            usage.put("inputTokens", result.usage().inputTokens());
            usage.put("outputTokens", result.usage().outputTokens());
            json(exchange, 200, response);
        } catch (TenancyAccessException failure) {
            // 会话被外部结束时 TurnGateway 抛这个；让 UI 显示“请新建会话”。
            error(exchange, 409, "E_SESSION_ENDED");
        } finally {
            running.set(false);
        }
    }

    private void cancel(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        boolean cancelled = running.get();
        if (cancelled) {
            TenancyContext current = context.get();
            if (current != null) {
                try {
                    server.stop(current);
                } catch (RuntimeException failure) {
                    log.warn("cancel failed session={}: {}", current.session().sessionId(),
                            failure.getMessage());
                }
            }
        }
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("cancelled", cancelled);
        json(exchange, 200, body);
    }

    private void health(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "GET");
        MossServer.Health health = server.health();
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("ok", health.storesOk() && !health.closing());
        TenancyContext current = context.get();
        if (current != null) {
            body.put("sessionId", current.session().sessionId());
        }
        body.put("inFlightTurns", health.inFlightTurns());
        json(exchange, 200, body);
    }

    private TenancyContext ensureEntered() {
        TenancyContext current = context.get();
        if (current != null) {
            return current;
        }
        synchronized (entering) {
            current = context.get();
            if (current == null) {
                current = server.enter(tenantId, provider, accountId, displayName);
                context.set(current);
                log.info("moss web entered tenant={} principal={} session={}",
                        current.tenant().tenantId(), current.principal().principalId(),
                        current.session().sessionId());
            }
            return current;
        }
    }

    private boolean authorized(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return false;
        }
        byte[] provided = header.substring("Bearer ".length()).getBytes(StandardCharsets.UTF_8);
        byte[] expected = serviceToken.getBytes(StandardCharsets.UTF_8);
        return java.security.MessageDigest.isEqual(provided, expected);
    }

    private void requireMethod(HttpExchange exchange, String method) {
        if (!method.equals(exchange.getRequestMethod())) {
            throw new IllegalArgumentException("method");
        }
    }

    private JsonNode body(HttpExchange exchange) throws IOException {
        try (InputStream input = exchange.getRequestBody()) {
            byte[] bytes = input.readNBytes(MAX_BODY + 1);
            if (bytes.length > MAX_BODY) {
                throw new IllegalArgumentException("body too large");
            }
            if (bytes.length == 0) {
                return JsonNodeFactory.instance.objectNode();
            }
            JsonNode node = mapper.readTree(bytes);
            if (node == null || !node.isObject()) {
                throw new IllegalArgumentException("body must be a json object");
            }
            return node;
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isTextual() ? null : value.asText();
    }

    private void json(HttpExchange exchange, int status, ObjectNode body) throws IOException {
        byte[] bytes = mapper.writeValueAsBytes(body);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void error(HttpExchange exchange, int status, String code) throws IOException {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("error", code);
        json(exchange, status, body);
    }
}
