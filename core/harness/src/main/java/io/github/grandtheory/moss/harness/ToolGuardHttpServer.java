package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import io.github.grandtheory.moss.application.toolguard.ResourceKind;
import io.github.grandtheory.moss.application.toolguard.ResourceRef;
import io.github.grandtheory.moss.application.toolguard.ToolDecision;
import io.github.grandtheory.moss.application.toolguard.ToolGuardException;
import io.github.grandtheory.moss.application.toolguard.ToolGuardService;
import io.github.grandtheory.moss.application.toolguard.ToolRequest;

/** 只绑回环的 Tool Guard 内部端点；插件用 token 绑定身份。 */
public final class ToolGuardHttpServer implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(ToolGuardHttpServer.class);
    private static final int MAX_BODY = 64 * 1024;
    private final ToolGuardService service;
    private final ToolGuardTokenRegistry tokens;
    private final ObjectMapper mapper = JsonMapper.builder().build();
    private HttpServer server;
    private ExecutorService executor;

    public ToolGuardHttpServer(ToolGuardService service, ToolGuardTokenRegistry tokens) {
        this.service = service;
        this.tokens = tokens;
    }

    public synchronized void start() throws IOException {
        if (server != null) {
            return;
        }
        // 明确绑 IPv4 回环：baseUrl 也写成 127.0.0.1，避免 JVM 偏好 IPv6 时
        // 绑到 ::1 而插件按 127.0.0.1 连不上。
        HttpServer created = HttpServer.create(
                new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0);
        executor = Executors.newVirtualThreadPerTaskExecutor();
        created.setExecutor(executor);
        created.createContext("/moss/tools/", this::handle);
        created.start();
        server = created;
        tokens.baseUrl("http://127.0.0.1:" + created.getAddress().getPort());
    }

    /** 测试/宿主诊断用：当前监听地址；未启动时为 null。 */
    String baseUrl() {
        return tokens.baseUrl();
    }

    @Override
    public synchronized void close() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        tokens.baseUrl(null);
    }

    private void handle(HttpExchange exchange) throws IOException {
        // 不能用 try-with-resources：它会在进入 catch 之前关闭 exchange，
        // 导致错误响应写不出去（客户端只看到 EOF）。只在 finally 收口。
        try {
            String token = bearer(exchange);
            Optional<ToolGuardTokenRegistry.Binding> resolved = tokens.resolve(token);
            if (resolved.isEmpty()) {
                error(exchange, 401, "E_UNAUTHORIZED");
                return;
            }
            ToolGuardTokenRegistry.Binding binding = resolved.get();
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/moss/tools/authorize")) {
                authorize(exchange, binding);
            } else if (path.equals("/moss/tools/dispatched")) {
                dispatched(exchange, binding);
            } else if (path.startsWith("/moss/tools/approvals/")) {
                approvalStatus(exchange, binding, path.substring("/moss/tools/approvals/".length()));
            } else {
                error(exchange, 404, "E_NOT_FOUND");
            }
        } catch (ToolGuardException failure) {
            error(exchange, statusOf(failure.code()), failure.code());
        } catch (IllegalArgumentException failure) {
            error(exchange, 400, "E_BAD_REQUEST");
        } catch (RuntimeException failure) {
            log.error("tool guard request failed: {}", exchange.getRequestURI(), failure);
            error(exchange, 503, "E_INTERNAL");
        } finally {
            exchange.close();
        }
    }

    private void authorize(HttpExchange exchange, ToolGuardTokenRegistry.Binding binding)
            throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            error(exchange, 405, "E_METHOD");
            return;
        }
        JsonNode body = body(exchange);
        String sessionId = text(body, "sessionId");
        if (!binding.sessionId().equals(sessionId)) {
            error(exchange, 403, "E_TOKEN_MISMATCH");
            return;
        }
        ResourceRef resource = resource(body.get("resource"));
        ToolRequest request = new ToolRequest(
                binding.actor(), binding.workspaceRoot(), sessionId,
                text(body, "toolCallId"), text(body, "tool"),
                optionalText(body, "path"), optionalText(body, "argsDigest"), resource);
        ToolDecision decision = service.authorize(request);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("decision", decision.outcome().name().toLowerCase(Locale.ROOT));
        if (decision.reason() != null) {
            response.put("reason", decision.reason());
        }
        if (decision.authorizationId() != null) {
            response.put("authorizationId", decision.authorizationId());
        }
        if (decision.approvalId() != null) {
            response.put("approvalId", decision.approvalId());
        }
        json(exchange, 200, response);
    }

    private void dispatched(HttpExchange exchange, ToolGuardTokenRegistry.Binding binding)
            throws IOException {
        if (!"POST".equals(exchange.getRequestMethod())) {
            error(exchange, 405, "E_METHOD");
            return;
        }
        JsonNode body = body(exchange);
        ToolGuardService.DispatchResult result = service.dispatched(
                binding.actor(), binding.sessionId(),
                text(body, "authorizationId"), text(body, "toolCallId"));
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("dispatched", result.dispatched());
        json(exchange, 200, response);
    }

    private void approvalStatus(HttpExchange exchange, ToolGuardTokenRegistry.Binding binding,
                                String approvalId) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            error(exchange, 405, "E_METHOD");
            return;
        }
        ToolGuardService.ApprovalView view =
                service.approvalStatus(approvalId, binding.actor(), binding.sessionId());
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("state", view.state());
        response.put("authorizationId", view.authorizationId());
        json(exchange, 200, response);
    }

    private JsonNode body(HttpExchange exchange) throws IOException {
        // 不能在这里 close 请求流：com.sun.httpserver 会在响应写出前关闭连接，
        // 客户端只看到 EOF。流的生命周期交给 handle() 里的 exchange.close()。
        InputStream input = exchange.getRequestBody();
        byte[] bytes = input.readNBytes(MAX_BODY + 1);
        if (bytes.length > MAX_BODY) {
            throw new IllegalArgumentException("body too large");
        }
        JsonNode node;
        try {
            node = mapper.readTree(new String(bytes, StandardCharsets.UTF_8));
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("invalid json", invalid);
        }
        if (node == null || !node.isObject()) {
            throw new IllegalArgumentException("body must be a json object");
        }
        return node;
    }

    private static ResourceRef resource(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        String owner = optionalText(node, "ownerPrincipalId");
        String kind = text(node, "kind");
        return new ResourceRef(owner, ResourceKind.valueOf(kind), text(node, "id"));
    }

    private static String bearer(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        if (header == null || !header.startsWith("Bearer ")) {
            return null;
        }
        return header.substring("Bearer ".length()).trim();
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || value.isNull() || value.asText().isBlank()) {
            throw new IllegalArgumentException("missing " + field);
        }
        return value.asText();
    }

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || value.isNull() || value.asText().isBlank()
                ? null : value.asText();
    }

    private void json(HttpExchange exchange, int status, JsonNode body) throws IOException {
        byte[] bytes = mapper.writeValueAsString(body).getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private void error(HttpExchange exchange, int status, String code) throws IOException {
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("decision", "deny");
        response.put("reason", code);
        json(exchange, status, response);
    }

    private static int statusOf(String code) {
        return switch (code) {
            case "E_NOT_FOUND" -> 404;
            case "E_CONFLICT", "E_ALREADY_DISPATCHED", "E_NOT_APPROVED", "E_NOT_PENDING",
                    "E_APPROVAL_EXPIRED", "E_DENIED" -> 409;
            case "E_TOKEN_MISMATCH" -> 403;
            case "E_AUDIT_UNAVAILABLE", "E_INTERNAL" -> 503;
            default -> 400;
        };
    }
}
