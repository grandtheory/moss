package io.github.grandtheory.moss.harness;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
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

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.audit.WebTurn;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.WebTurnStore;
import io.github.grandtheory.moss.application.toolguard.ToolActor;
import io.github.grandtheory.moss.application.toolguard.ToolDecision;
import io.github.grandtheory.moss.application.toolguard.ToolGuardException;
import io.github.grandtheory.moss.application.toolguard.ToolGuardService;
import io.github.grandtheory.moss.application.toolguard.ToolRequest;
import io.github.grandtheory.moss.application.toolguard.TurnLedger;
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
    private final ToolGuardService toolGuard;
    private final TurnLedger turnLedger;
    private final WebTurnStore webTurns;
    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final AtomicReference<TenancyContext> context = new AtomicReference<>();
    private final AtomicReference<PrincipalContext> identity = new AtomicReference<>();
    private final AtomicReference<RuntimeInfo> runtime = new AtomicReference<>();
    private final AtomicReference<Path> workspaceRoot = new AtomicReference<>();
    private final ConcurrentHashMap<String, String> turnIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, String> activeTurns = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final Object entering = new Object();

    /** Host 上报的最小身份；不创建 Session，Session 在 P2 由 DSH 事件采纳。 */
    record RuntimeInfo(String runtimeId, long pid, String profile) {
    }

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
        this(server, tenantId, provider, accountId, displayName, serviceToken, null, null, null);
    }

    public MossWebControl(MossServer server, String tenantId, String provider,
                          String accountId, String displayName, String serviceToken,
                          ToolGuardService toolGuard, TurnLedger turnLedger,
                          WebTurnStore webTurns) {
        this.server = server;
        this.tenantId = tenantId;
        this.provider = provider;
        this.accountId = accountId;
        this.displayName = displayName;
        this.serviceToken = serviceToken;
        this.toolGuard = toolGuard;
        this.turnLedger = turnLedger;
        this.webTurns = webTurns;
    }

    /** {@code moss web} 启动时把解析好的固定身份交给 Control。 */
    public void bind(PrincipalContext resolved) {
        identity.set(resolved);
    }

    /** 同时绑定 Principal 的 workspace 根，Tool Guard 的文件边界以它为准。 */
    public void bind(PrincipalContext resolved, Path workspace) {
        identity.set(resolved);
        workspaceRoot.set(workspace);
    }

    /** 测试或未显式绑定时按配置解析一次；不创建 Session。 */
    private PrincipalContext identity() {
        PrincipalContext current = identity.get();
        if (current != null) {
            return current;
        }
        synchronized (entering) {
            current = identity.get();
            if (current == null) {
                current = server.resolve(tenantId, provider, accountId, displayName);
                identity.set(current);
            }
            return current;
        }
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
                case "/moss/web/runtime/ready" -> runtimeReady(exchange);
                case "/moss/web/runtime/stopped" -> runtimeStopped(exchange);
                case "/moss/web/session/created" -> sessionCreated(exchange);
                case "/moss/web/session/disposed" -> sessionDisposed(exchange);
                case "/moss/web/turn/authorize" -> turnAuthorize(exchange);
                case "/moss/web/turn/ended" -> turnEnded(exchange);
                case "/moss/web/tool/authorize" -> toolAuthorize(exchange);
                case "/moss/web/tool/dispatched" -> toolDispatched(exchange);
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

    /**
     * Host 启动后上报自己的 runtime id。P1 只记录身份与健康状态；不创建 Session，
     * 也不接受 Host 自报 Principal——归属仍由固定的 tenant/provider/account 决定。
     */
    private void runtimeReady(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String runtimeId = text(request, "runtimeId");
        if (runtimeId == null || runtimeId.isBlank()) {
            error(exchange, 400, "E_RUNTIME_ID_REQUIRED");
            return;
        }
        String profile = text(request, "profile");
        long pid = request.path("pid").isNumber() ? request.path("pid").asLong() : -1L;
        runtime.set(new RuntimeInfo(runtimeId, pid, profile));
        log.info("moss runtime ready id={} pid={} profile={} principal={}/{}",
                runtimeId, pid, profile, provider, accountId);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        response.put("runtimeId", runtimeId);
        response.put("principal", provider + "/" + accountId);
        json(exchange, 200, response);
    }

    private void runtimeStopped(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        RuntimeInfo stopped = runtime.getAndSet(null);
        if (stopped != null) {
            log.info("moss runtime stopped id={}", stopped.runtimeId());
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    private void sessionCreated(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        io.github.grandtheory.moss.domain.Session adopted =
                server.adoptSession(identity(), sessionId);
        log.info("moss web session adopted id={} principal={} workspace={}",
                adopted.sessionId(), adopted.scope().principalId(), adopted.scope().workspaceId());
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        response.put("sessionId", adopted.sessionId());
        response.put("workspaceId", adopted.scope().workspaceId());
        response.put("agentId", adopted.scope().agentId());
        json(exchange, 200, response);
    }

    private void sessionDisposed(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        server.endAdoptedSession(identity(), sessionId);
        turnIds.forEach((key, turnId) -> {
            if (key.startsWith(sessionId + ":") && turnIds.remove(key, turnId)) {
                endTurn(sessionId, turnId, "ENDED");
            }
        });
        log.info("moss web session disposed id={}", sessionId);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    /**
     * 每个 DSH step 都会触发 pre-step；同一个 (session, turn) 必须返回同一个 Moss turnId，
     * 避免重试/多 step 重复授权。
     */
    private void turnAuthorize(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        JsonNode turnNode = request.get("turn");
        if (turnNode == null || !turnNode.isIntegralNumber() || turnNode.asLong() < 1) {
            error(exchange, 400, "E_TURN_REQUIRED");
            return;
        }
        long turn = turnNode.asLong();
        try {
            server.requireAdoptedSession(identity(), sessionId);
        } catch (TenancyAccessException denied) {
            // 拒绝也要有审计：生成 turnId 并落一条 DENIED，后续 turn/end 收口为 BLOCKED。
            // 只有属于本 Principal 的 session 才写，避免跨 scope 的请求污染别人的审计。
            String deniedTurnId = turnIds.computeIfAbsent(
                    sessionId + ":" + turn, key -> turnIdFor(sessionId, turn));
            PrincipalContext who = identity();
            java.util.Optional<io.github.grandtheory.moss.domain.SessionStatus> owned =
                    server.ownedSessionStatus(who, sessionId);
            if (webTurns != null && owned.isPresent()) {
                webTurns.authorized(new WebTurn(
                        deniedTurnId, sessionId,
                        who.tenant().tenantId(), who.principal().principalId(),
                        who.workspace().workspaceId(), who.agent().agentId(),
                        turn, "DENIED", Instant.now(), null));
            }
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("allow", false);
            response.put("reason", denyReason(owned));
            response.put("turnId", deniedTurnId);
            json(exchange, 200, response);
            return;
        }
        String turnId = turnIds.computeIfAbsent(
                sessionId + ":" + turn, key -> turnIdFor(sessionId, turn));
        beginTurn(sessionId, turnId);
        if (webTurns != null) {
            PrincipalContext who = identity();
            webTurns.authorized(new WebTurn(
                    turnId, sessionId,
                    who.tenant().tenantId(), who.principal().principalId(),
                    who.workspace().workspaceId(), who.agent().agentId(),
                    turn, "AUTHORIZED", Instant.now(), null));
        }
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("allow", true);
        response.put("sessionId", sessionId);
        response.put("turn", turn);
        response.put("turnId", turnId);
        json(exchange, 200, response);
    }

    private void turnEnded(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        if (sessionId == null || sessionId.isBlank()) {
            error(exchange, 400, "E_SESSION_ID_REQUIRED");
            return;
        }
        JsonNode turnNode = request.get("turn");
        long turn = turnNode != null && turnNode.isIntegralNumber() ? turnNode.asLong() : -1L;
        String status = text(request, "status");
        if (turn >= 1) {
            String normalized = status == null ? "UNKNOWN" : status.toUpperCase(Locale.ROOT);
            String turnId = turnIds.remove(sessionId + ":" + turn);
            if (turnId != null) {
                endTurn(sessionId, turnId, normalized);
            } else if (server.ownsSession(identity(), sessionId)) {
                // Control/Host 重启后 turnIds 为空；DSH resume 会补发 interrupted
                // turn/end，按 (session_id, dsh_turn) 收口上一进程留下的审计行。
                activeTurns.remove(sessionId, turnIdFor(sessionId, turn));
                if (webTurns != null) {
                    webTurns.endedBySessionTurn(sessionId, turn, normalized, Instant.now());
                }
            }
        }
        log.info("moss web turn ended session={} turn={} status={}",
                sessionId, turn, status);
        ObjectNode response = JsonNodeFactory.instance.objectNode();
        response.put("accepted", true);
        json(exchange, 200, response);
    }

    private void toolAuthorize(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (toolGuard == null || turnLedger == null) {
            error(exchange, 503, "E_GUARD_DISABLED");
            return;
        }
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        String toolCallId = text(request, "toolCallId");
        String tool = text(request, "tool");
        if (sessionId == null || toolCallId == null || tool == null) {
            error(exchange, 400, "E_TOOL_REQUEST_INCOMPLETE");
            return;
        }
        try {
            server.requireAdoptedSession(identity(), sessionId);
        } catch (TenancyAccessException denied) {
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("decision", "deny");
            response.put("reason", denyReason(server.ownedSessionStatus(identity(), sessionId)));
            json(exchange, 200, response);
            return;
        }
        Path root = workspaceRoot.get();
        if (root == null) {
            error(exchange, 503, "E_WORKSPACE_UNAVAILABLE");
            return;
        }
        ToolRequest toolRequest = new ToolRequest(
                actor(), root, sessionId, toolCallId, tool,
                relativeToWorkspace(optionalText(request, "path"), root),
                optionalText(request, "argsDigest"), null);
        try {
            ToolDecision decision = toolGuard.authorize(toolRequest);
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
            log.info("moss web tool authorize session={} tool={} decision={} reason={}",
                    sessionId, tool, decision.outcome(), decision.reason());
            json(exchange, 200, response);
        } catch (ToolGuardException failure) {
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("decision", "deny");
            response.put("reason", failure.code());
            json(exchange, statusOfToolGuard(failure.code()), response);
        }
    }

    private void toolDispatched(HttpExchange exchange) throws IOException {
        requireMethod(exchange, "POST");
        if (toolGuard == null) {
            error(exchange, 503, "E_GUARD_DISABLED");
            return;
        }
        JsonNode request = body(exchange);
        String sessionId = text(request, "sessionId");
        String authorizationId = text(request, "authorizationId");
        String toolCallId = text(request, "toolCallId");
        if (sessionId == null || authorizationId == null || toolCallId == null) {
            error(exchange, 400, "E_DISPATCH_INCOMPLETE");
            return;
        }
        try {
            server.requireAdoptedSession(identity(), sessionId);
            ToolGuardService.DispatchResult result = toolGuard.dispatched(
                    actor(), sessionId, authorizationId, toolCallId);
            log.info("moss web tool dispatched session={} authorization={}",
                    sessionId, authorizationId);
            ObjectNode response = JsonNodeFactory.instance.objectNode();
            response.put("dispatched", result.dispatched());
            json(exchange, 200, response);
        } catch (TenancyAccessException denied) {
            error(exchange, 403, "E_SESSION_ENDED");
        } catch (ToolGuardException failure) {
            error(exchange, statusOfToolGuard(failure.code()), failure.code());
        }
    }

    /**
     * DSH 工具通常上报绝对路径；Tool Guard 的边界策略要求 workspace 相对路径。
     *
     * <p>这里只做字面前缀裁剪，<b>不</b> normalize：`dir-link/../outside` 必须把
     * `..` 和符号链接原样留给 {@code WorkspacePathPolicy} 做物理 resolve，否则
     * 绝对路径会先被 lexical normalize 成“看起来在 workspace 内”。不在 workspace
     * 字面之下的绝对路径原样返回，由策略按绝对路径拒绝。
     */
    static String relativeToWorkspace(String path, Path workspaceRoot) {
        if (path == null) {
            return null;
        }
        try {
            Path candidate = Path.of(path);
            if (!candidate.isAbsolute()) {
                return path;
            }
            Path root = workspaceRoot.toAbsolutePath().normalize();
            Path absolute = candidate.toAbsolutePath();
            int rootCount = root.getNameCount();
            if (absolute.getNameCount() <= rootCount) {
                return path;
            }
            for (int i = 0; i < rootCount; i++) {
                if (!absolute.getName(i).equals(root.getName(i))) {
                    return path;
                }
            }
            // Path.relativize() normalizes and would erase `dir-link/..`; subpath()
            // keeps the components for WorkspacePathPolicy's physical resolve.
            return absolute.subpath(rootCount, absolute.getNameCount()).toString();
        } catch (RuntimeException invalid) {
            return path;
        }
    }

    private ToolActor actor() {
        PrincipalContext who = identity();
        return new ToolActor(
                who.tenant().tenantId(), who.principal().principalId(),
                who.workspace().workspaceId(), who.agent().agentId());
    }

    private synchronized void beginTurn(String sessionId, String turnId) {
        if (turnLedger == null) {
            return;
        }
        String active = activeTurns.get(sessionId);
        if (turnId.equals(active)) {
            return;
        }
        if (active != null) {
            turnLedger.end(sessionId, active);
        }
        turnLedger.begin(sessionId, turnId);
        activeTurns.put(sessionId, turnId);
    }

    private synchronized void endTurn(String sessionId, String turnId, String status) {
        if (turnLedger != null) {
            turnLedger.end(sessionId, turnId);
        }
        activeTurns.remove(sessionId, turnId);
        if (webTurns != null) {
            webTurns.ended(turnId, status, Instant.now());
        }
    }

    private static String denyReason(
            java.util.Optional<io.github.grandtheory.moss.domain.SessionStatus> owned) {
        return owned
                .map(status -> status == io.github.grandtheory.moss.domain.SessionStatus.ENDED
                        ? "E_SESSION_ENDED" : "E_IDENTITY_DISABLED")
                .orElse("E_ACCESS_DENIED");
    }

    /**
     * 从 {@code (sessionId, dshTurn)} 确定性派生 turnId：Control 重启或同轮重试时
     * 生成同一个 id，避免 {@code web_turns} 的 (session_id, dsh_turn) 唯一约束冲突。
     */
    private static String turnIdFor(String sessionId, long turn) {
        return "t_" + UUID.nameUUIDFromBytes(
                (sessionId + ":" + turn).getBytes(StandardCharsets.UTF_8));
    }

    private static int statusOfToolGuard(String code) {
        return switch (code) {
            case "E_NOT_FOUND" -> 404;
            case "E_CONFLICT", "E_DENIED", "E_ALREADY_DISPATCHED",
                    "E_NOT_APPROVED", "E_NOT_PENDING", "E_APPROVAL_EXPIRED" -> 409;
            case "E_AUDIT_UNAVAILABLE", "E_INTERNAL" -> 503;
            default -> 400;
        };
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
        TenancyContext current = ensureEntered();
        if (!running.compareAndSet(false, true)) {
            error(exchange, 409, "E_TURN_IN_PROGRESS");
            return;
        }
        Object writeLock = new Object();
        try {
            exchange.getResponseHeaders().set("Content-Type", "application/x-ndjson");
            // 0 表示 chunked：事件边到边写，浏览器不必等整轮结束。
            exchange.sendResponseHeaders(200, 0);
            TurnResult result = server.submit(current, text,
                    event -> writeEvent(exchange, writeLock, event));
            writeResult(exchange, writeLock, result.status().name(),
                    result.finalText(), result.error(), result);
        } catch (TenancyAccessException failure) {
            // 会话被外部结束时 TurnGateway 抛这个；让 UI 显示“请新建会话”。
            writeResult(exchange, writeLock, "FAILED", null, "E_SESSION_ENDED", null);
        } catch (IllegalStateException failure) {
            writeResult(exchange, writeLock, "FAILED", null, "E_UNAVAILABLE", null);
        } catch (RuntimeException failure) {
            log.error("moss web prompt failed", failure);
            writeResult(exchange, writeLock, "FAILED", null, "E_INTERNAL", null);
        } finally {
            running.set(false);
        }
    }

    private void writeEvent(HttpExchange exchange, Object lock, TurnEvent event) {
        try {
            writeLine(exchange, lock, "{\"type\":\"event\",\"event\":" + event.json() + "}");
        } catch (IOException failure) {
            // 浏览器断开时不能把 Runtime 的读取线程带崩；TurnService 会记下这个失败。
            throw new UncheckedIOException(failure);
        }
    }

    private void writeResult(HttpExchange exchange, Object lock, String status,
                             String finalText, String error, TurnResult result) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.put("type", "result");
        body.put("status", status);
        if (finalText != null) {
            body.put("finalText", finalText);
        }
        if (error != null && !error.isBlank()) {
            body.put("error", error);
        }
        if (result != null) {
            ObjectNode usage = body.putObject("usage");
            usage.put("inputTokens", result.usage().inputTokens());
            usage.put("outputTokens", result.usage().outputTokens());
        }
        try {
            writeLine(exchange, lock, mapper.writeValueAsString(body));
        } catch (IOException failure) {
            log.debug("moss web prompt result write failed: {}", failure.getMessage());
        }
    }

    private static void writeLine(HttpExchange exchange, Object lock, String line)
            throws IOException {
        byte[] bytes = (line + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (lock) {
            OutputStream out = exchange.getResponseBody();
            out.write(bytes);
            out.flush();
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
        RuntimeInfo currentRuntime = runtime.get();
        body.put("runtimeReady", currentRuntime != null);
        if (currentRuntime != null) {
            body.put("runtimeId", currentRuntime.runtimeId());
        }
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

    private static String optionalText(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isTextual() || value.asText().isBlank()
                ? null : value.asText();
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
