package io.github.grandtheory.moss.portal.node;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Service;

import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.harness.MossAssembly;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 节点 origin：嵌入认证、只读文件 API 与到本机 DSH 的 HTTP/SSE 隧道。 */
@Service
public class NodeFrontDoorService {

    private static final Pattern SESSION_FILES =
            Pattern.compile("^/__moss/sessions/([^/]+)/files$");
    private static final Pattern SESSION_DOWNLOAD =
            Pattern.compile("^/__moss/sessions/([^/]+)/files/download$");
    private static final Set<String> REQUEST_HEADERS = Set.of(
            "accept", "accept-encoding", "accept-language", "content-type",
            "if-none-match", "if-modified-since",
            "range", "cache-control", "pragma", "x-requested-with", "last-event-id");
    private static final Set<String> RESPONSE_SKIP = Set.of(
            "set-cookie", "connection", "transfer-encoding", "keep-alive", "upgrade",
            "proxy-authenticate", "proxy-authorization", "te", "trailer", "content-length");

    private final NodeOriginResolver origins;
    private final NodeEmbedTicketService tickets;
    private final LocalFileService localFiles;
    private final NodeRegistryService registry;
    private final NodeConnectionPort connections;
    private final NodeProxyTunnel tunnel;
    private final MossPortalProperties properties;
    private final NodeAssetCache assetCache;
    private final PortalAuditService audit;

    public NodeFrontDoorService(MossAssembly assembly, NodeOriginResolver origins,
                                NodeEmbedTicketService tickets, LocalFileService localFiles,
                                NodeProxyTunnel tunnel, MossPortalProperties properties) {
        this.origins = origins;
        this.tickets = tickets;
        this.localFiles = localFiles;
        this.registry = assembly.nodeRegistryService();
        this.connections = assembly.nodeConnections();
        this.tunnel = tunnel;
        this.properties = properties;
        this.assetCache = new NodeAssetCache(properties.nodes().assetCacheMaxBytes());
        this.audit = assembly.portalAudit();
    }

    NodeAssetCache assetCache() {
        return assetCache;
    }

    public static final String VIEW_ATTRIBUTE = "moss.node.view";

    public void handle(HttpServletRequest request, HttpServletResponse response) throws IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        try {
            if (path.equals("/__moss/auth")) {
                handleAuth(request, response);
                return;
            }
            if (path.equals("/__moss/embed/context")) {
                handleContext(request, response);
                return;
            }
            Matcher files = SESSION_FILES.matcher(path);
            if (files.matches() && "GET".equalsIgnoreCase(request.getMethod())) {
                handleList(request, response, files.group(1));
                return;
            }
            Matcher download = SESSION_DOWNLOAD.matcher(path);
            if (download.matches() && "GET".equalsIgnoreCase(request.getMethod())) {
                handleDownload(request, response, download.group(1));
                return;
            }
            if (path.startsWith("/__moss/")) {
                writeJson(response, 404, Map.of("error", "E_NOT_FOUND"));
                return;
            }
            try {
                handleProxy(request, response, path);
            } catch (NodeException failure) {
                recordProxyDenied(request, failure.code());
                throw failure;
            }
        } catch (NodeException failure) {
            int status = nodeStatus(failure.code());
            if (!response.isCommitted()) {
                writeJson(response, status, Map.of(
                        "error", failure.code(),
                        "message", failure.getMessage() == null ? "节点请求失败" : failure.getMessage()));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            if (!response.isCommitted()) {
                writeJson(response, 504, Map.of("error", "E_NODE_TIMEOUT"));
            }
        } catch (IllegalStateException failure) {
            if (!response.isCommitted()) {
                writeJson(response, 503, Map.of("error", "E_NODE_OFFLINE"));
            }
        }
    }

    private void handleAuth(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        String ticket = request.getParameter("ticket");
        String session = request.getParameter("session");
        NodeEmbedTicketService.View view;
        try {
            view = tickets.consumeTicket(ticket, session);
        } catch (NodeException invalid) {
            response.setStatus(401);
            response.setContentType("text/plain;charset=UTF-8");
            response.getWriter().write("嵌入链接已失效，请从工作台重新打开本地会话。");
            return;
        }
        boolean secure = origins.originFor(view.nodeId()).startsWith("https://");
        StringBuilder cookie = new StringBuilder();
        cookie.append(NodeEmbedTicketService.VIEW_COOKIE).append('=')
                .append(view.viewId())
                .append("; Path=/; HttpOnly; SameSite=Lax; Max-Age=28800");
        if (secure) {
            cookie.append("; Secure");
        }
        response.addHeader("Set-Cookie", cookie.toString());
        response.setHeader("Cache-Control", "no-store");
        String target = "/?moss_embed=1&moss_session="
                + URLEncoder.encode(session == null ? view.sessionId() : session,
                StandardCharsets.UTF_8);
        response.sendRedirect(target);
    }

    private void handleContext(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        ViewHolder holder = view(request);
        NodeEmbedTicketService.View view = holder.view;
        NodeRegistryService.NodeView nodeView;
        try {
            nodeView = registry.view(registry.requireOwnedNode(
                    view.tenantId(), view.principalId(), view.nodeId()));
        } catch (NodeException missing) {
            writeJson(response, 401, Map.of("error", "E_NODE_VIEW_INVALID"));
            return;
        }
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("nodeId", nodeView.nodeId());
        node.put("name", nodeView.name());
        node.put("status", nodeView.status().wire());
        node.put("mossHome", nodeView.mossHome());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("node", node);
        body.put("sessionId", view.sessionId());
        body.put("principal", Map.of("displayName",
                view.displayName() == null ? "" : view.displayName()));
        writeJson(response, 200, body);
    }

    private void handleList(HttpServletRequest request, HttpServletResponse response,
                            String sessionId) throws IOException {
        ViewHolder holder = view(request);
        String path = request.getParameter("path");
        LocalFileService.FileListing listing = localFiles.list(
                holder.view.tenantId(), holder.view.principalId(), holder.nodeId,
                sessionId, path);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("path", listing.path());
        List<Map<String, Object>> entries = new java.util.ArrayList<>();
        for (LocalFileService.FileEntry entry : listing.entries()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", entry.name());
            item.put("kind", entry.kind());
            if (entry.size() != null) {
                item.put("size", entry.size());
            }
            if (entry.mtime() != null) {
                item.put("mtime", entry.mtime().toString());
            }
            entries.add(item);
        }
        body.put("entries", entries);
        response.setHeader("Cache-Control", "no-store");
        response.setHeader("X-Content-Type-Options", "nosniff");
        writeJson(response, 200, body);
    }

    private void handleDownload(HttpServletRequest request, HttpServletResponse response,
                                String sessionId) throws IOException, InterruptedException {
        ViewHolder holder = view(request);
        String path = request.getParameter("path");
        if (path == null || path.isBlank()) {
            throw new NodeException("E_FILE_NOT_REGULAR", "不能下载项目根目录");
        }
        BlockingQueue<Object> queue = new LinkedBlockingQueue<>(128);
        AtomicBoolean overflow = new AtomicBoolean(false);
        String streamId = localFiles.download(holder.view.tenantId(), holder.view.principalId(),
                holder.nodeId, sessionId, path,
                new io.github.grandtheory.moss.application.port.NodeStreamSink() {
                    @Override
                    public void onChunk(byte[] data) {
                        if (!queue.offer(data)) overflow.set(true);
                    }

                    @Override
                    public void onEnd(long size) {
                        if (!queue.offer(END)) overflow.set(true);
                    }

                    @Override
                    public void onError(String code, String message) {
                        if (!queue.offer(new StreamError(normalizeFileError(code), message))) {
                            overflow.set(true);
                        }
                    }
                });
        boolean completed = false;
        try {
            Object first = queue.poll(20, TimeUnit.SECONDS);
            if (first == null) {
                throw new NodeException(NodeException.OFFLINE, "节点响应超时");
            }
            if (first instanceof StreamError error) {
                throw new NodeException(error.code, error.message);
            }
            if (overflow.get()) {
                throw new NodeException("E_NODE_OVERLOAD", "文件流积压过多，请重试");
            }
            String filename = path.contains("/") ? path.substring(path.lastIndexOf('/') + 1) : path;
            String encoded = URLEncoder.encode(filename, StandardCharsets.UTF_8)
                    .replace("+", "%20");
            response.setStatus(200);
            response.setContentType("application/octet-stream");
            response.setHeader("Content-Disposition",
                    "attachment; filename=\"download\"; filename*=UTF-8''" + encoded);
            response.setHeader("Cache-Control", "no-store");
            response.setHeader("X-Content-Type-Options", "nosniff");
            OutputStream out = response.getOutputStream();
            Object next = first;
            while (!(next instanceof EndMarker)) {
                if (overflow.get()) {
                    throw streamFailure(response, "E_NODE_OVERLOAD", "文件流积压过多，请重试");
                }
                if (next instanceof StreamError error) {
                    throw streamFailure(response, error.code, error.message);
                }
                if (next instanceof byte[] data) {
                    out.write(data);
                    out.flush();
                }
                next = queue.poll(60, TimeUnit.SECONDS);
                if (next == null) {
                    throw streamFailure(response, "E_NODE_TIMEOUT", "文件下载超时");
                }
            }
            completed = true;
            out.flush();
        } finally {
            if (!completed && streamId != null) {
                connections.cancelStream(holder.nodeId, streamId);
            }
        }
    }

    private static IOException streamFailure(HttpServletResponse response, String code, String message) {
        if (!response.isCommitted()) {
            throw new NodeException(code, message);
        }
        return new StreamBrokenException(code);
    }

    private static final class StreamBrokenException extends IOException {
        StreamBrokenException(String code) {
            super("stream aborted: " + code);
        }
    }

    private void handleProxy(HttpServletRequest request, HttpServletResponse response, String path)
            throws IOException, InterruptedException {
        ViewHolder holder = view(request);
        registry.requireUsable(holder.view.tenantId(), holder.view.principalId(),
                holder.nodeId);
        String query = request.getQueryString();
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        Map<String, String> headers = new LinkedHashMap<>();
        java.util.Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (REQUEST_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                headers.put(name, request.getHeader(name));
            }
        }
        byte[] body = readBody(request);
        String acceptEncoding = headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("accept-encoding"))
                .map(Map.Entry::getValue).findFirst().orElse("");
        String cacheKey = null;
        if (("GET".equals(method) || "HEAD".equals(method))
                && isStaticAssetPath(path) && request.getHeader("Range") == null) {
            String dshVersion = "";
            try {
                dshVersion = registry.requireOwnedNode(holder.view.tenantId(),
                        holder.view.principalId(), holder.nodeId).dshVersion();
            } catch (NodeException ignored) {
                dshVersion = "";
            }
            cacheKey = holder.nodeId + "|" + dshVersion + "|" + path + "|"
                    + (query == null ? "" : query) + "|" + acceptEncoding;
            NodeAssetCache.Entry cached = assetCache.get(cacheKey);
            if (cached != null) {
                serveCached(request, response, cached);
                return;
            }
        }
        NodeProxyTunnel.HttpHandle handle = tunnel.openHttp(
                holder.nodeId, method, path, query, headers, body);
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            NodeProxyTunnel.HttpEvent first = null;
            try {
                while (first == null && System.nanoTime() < deadline) {
                    first = handle.next(500);
                }
            } catch (InterruptedException interrupted) {
                handle.cancel();
                Thread.currentThread().interrupt();
                writeProxyTimeout(response);
                return;
            }
            if (first == null) {
                handle.cancel();
                writeProxyTimeout(response);
                return;
            }
            if (first instanceof NodeProxyTunnel.Error error) {
                handle.cancel();
                writeJson(response, 502, Map.of("error", error.code(),
                        "message", error.message()));
                return;
            }
            if (!(first instanceof NodeProxyTunnel.Start start)) {
                handle.cancel();
                writeJson(response, 502, Map.of("error", "E_PROXY_INVALID"));
                return;
            }
            response.setStatus(start.status());
            applyResponseHeaders(response, start.headers());
            boolean sse = start.headers().entrySet().stream().anyMatch(entry ->
                    entry.getKey().equalsIgnoreCase("content-type")
                            && entry.getValue().startsWith("text/event-stream"));
            if (sse) {
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
            }
            if ("HEAD".equals(method)) {
                // HEAD 只回响应头；取消上游流，避免无人消费的事件队列与长连接泄漏。
                handle.cancel();
                return;
            }
            boolean cacheable = cacheKey != null && start.status() == 200
                    && isStaticContentType(start.headers())
                    && !hasNoStore(start.headers())
                    && start.headers().keySet().stream()
                    .noneMatch(name -> name.equalsIgnoreCase("set-cookie"));
            long maxAssetBytes = properties.nodes().assetCacheMaxBytes();
            ByteArrayOutputStream buffered = cacheable ? new ByteArrayOutputStream() : null;
            boolean cachePartial = cacheable;
            OutputStream out = null;
            while (true) {
                NodeProxyTunnel.HttpEvent event;
                try {
                    event = handle.next(sse ? 60_000 : 30_000);
                } catch (InterruptedException interrupted) {
                    handle.cancel();
                    Thread.currentThread().interrupt();
                    if (response.isCommitted()) {
                        throw new StreamBrokenException("E_NODE_TIMEOUT");
                    }
                    writeProxyTimeout(response);
                    return;
                }
                if (event == null) {
                    handle.cancel();
                    if (response.isCommitted()) {
                        throw new StreamBrokenException("E_NODE_TIMEOUT");
                    }
                    writeProxyTimeout(response);
                    return;
                }
                if (event instanceof NodeProxyTunnel.Chunk chunk) {
                    if (out == null) {
                        out = response.getOutputStream();
                    }
                    out.write(chunk.data());
                    out.flush();
                    if (cachePartial && buffered != null) {
                        if (buffered.size() + chunk.data().length > maxAssetBytes) {
                            cachePartial = false;
                            buffered = null;
                        } else {
                            buffered.write(chunk.data());
                        }
                    }
                } else if (event instanceof NodeProxyTunnel.End) {
                    if (cachePartial && buffered != null && cacheKey != null) {
                        assetCache.put(cacheKey, new NodeAssetCache.Entry(
                                start.status(), new LinkedHashMap<>(start.headers()),
                                buffered.toByteArray()));
                    }
                    break;
                } else if (event instanceof NodeProxyTunnel.Error error) {
                    handle.cancel();
                    if (!response.isCommitted()) {
                        response.reset();
                        writeJson(response, 502, Map.of("error", error.code(),
                                "message", error.message()));
                        return;
                    }
                    throw new StreamBrokenException(error.code());
                }
            }
            if (out != null) {
                out.flush();
            }
        } catch (IOException disconnected) {
            handle.cancel();
            if (disconnected instanceof StreamBrokenException) {
                throw disconnected;
            }
        }
    }

    private void applyResponseHeaders(HttpServletResponse response,
                                      Map<String, String> headers) {
        String rewrittenCsp = null;
        for (Map.Entry<String, String> header : headers.entrySet()) {
            String lower = header.getKey().toLowerCase(Locale.ROOT);
            if (RESPONSE_SKIP.contains(lower) || "x-frame-options".equals(lower)) {
                continue;
            }
            if ("content-security-policy".equals(lower)) {
                rewrittenCsp = rewriteCspForEmbed(header.getValue());
                continue;
            }
            response.setHeader(header.getKey(), header.getValue());
        }
        String ancestors = "frame-ancestors " + parentOrigin();
        response.setHeader("Content-Security-Policy",
                rewrittenCsp == null || rewrittenCsp.isBlank()
                        ? ancestors : rewrittenCsp + "; " + ancestors);
    }

    private String parentOrigin() {
        try {
            java.net.URI uri = java.net.URI.create(properties.baseUrl());
            if (uri.getScheme() != null && uri.getHost() != null) {
                return uri.getScheme() + "://" + uri.getHost()
                        + (uri.getPort() == -1 ? "" : ":" + uri.getPort());
            }
        } catch (RuntimeException ignored) {
        }
        return "'self'";
    }

    private static void writeProxyTimeout(HttpServletResponse response) throws IOException {
        if (!response.isCommitted()) {
            response.reset();
            writeJson(response, 504, Map.of("error", "E_NODE_TIMEOUT"));
        }
    }

    private void serveCached(HttpServletRequest request, HttpServletResponse response,
                             NodeAssetCache.Entry cached) throws IOException {
        applyResponseHeaders(response, cached.headers());
        String ifNoneMatch = request.getHeader("If-None-Match");
        String etag = cached.headers().entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("etag"))
                .map(Map.Entry::getValue).findFirst().orElse(null);
        if (ifNoneMatch != null && etag != null && etag.equals(ifNoneMatch)) {
            response.setStatus(304);
            return;
        }
        response.setStatus(cached.status());
        if ("HEAD".equalsIgnoreCase(request.getMethod())) {
            return;
        }
        OutputStream out = response.getOutputStream();
        out.write(cached.body());
        out.flush();
    }

    private static boolean isStaticAssetPath(String path) {
        String lower = path == null ? "" : path.toLowerCase(Locale.ROOT);
        return lower.endsWith(".js") || lower.endsWith(".mjs") || lower.endsWith(".css")
                || lower.endsWith(".map") || lower.endsWith(".wasm")
                || lower.endsWith(".woff") || lower.endsWith(".woff2")
                || lower.endsWith(".ttf") || lower.endsWith(".otf")
                || lower.endsWith(".svg") || lower.endsWith(".png")
                || lower.endsWith(".jpg") || lower.endsWith(".jpeg")
                || lower.endsWith(".gif") || lower.endsWith(".webp")
                || lower.endsWith(".ico");
    }

    private static boolean isStaticContentType(Map<String, String> headers) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("content-type"))
                .map(Map.Entry::getValue)
                .findFirst()
                .map(value -> value.startsWith("text/javascript")
                        || value.startsWith("text/css")
                        || value.startsWith("application/javascript")
                        || value.startsWith("application/font")
                        || value.startsWith("font/")
                        || value.startsWith("image/")
                        || value.startsWith("application/wasm")
                        || value.startsWith("text/x-component")
                        || value.startsWith("application/x-component"))
                .orElse(false);
    }

    private static boolean hasNoStore(Map<String, String> headers) {
        return headers.entrySet().stream()
                .filter(entry -> entry.getKey().equalsIgnoreCase("cache-control"))
                .map(Map.Entry::getValue)
                .anyMatch(value -> value.toLowerCase(Locale.ROOT).contains("no-store"));
    }

    private static byte[] readBody(HttpServletRequest request) throws IOException {
        if ("GET".equalsIgnoreCase(request.getMethod())
                || "HEAD".equalsIgnoreCase(request.getMethod())) {
            return new byte[0];
        }
        int limit = 32 * 1024 * 1024;
        try (InputStream input = request.getInputStream()) {
            byte[] bytes = input.readNBytes(limit + 1);
            if (bytes.length > limit) {
                throw new NodeException("E_REQUEST_TOO_LARGE", "请求体超过 32MB 上限");
            }
            return bytes;
        }
    }

    static String rewriteCspForEmbed(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        String[] directives = value.split(";");
        StringBuilder out = new StringBuilder();
        for (String directive : directives) {
            String trimmed = directive.trim();
            if (trimmed.isEmpty() || trimmed.toLowerCase(Locale.ROOT)
                    .startsWith("frame-ancestors")) {
                continue;
            }
            if (out.length() > 0) {
                out.append(';');
            }
            out.append(' ').append(trimmed);
        }
        return out.toString().trim();
    }

    private void recordProxyDenied(HttpServletRequest request, String code) {
        try {
            NodeEmbedTicketService.View view = NodeEmbedTicketService.resolveCookie(
                    request.getHeader("Cookie"), tickets);
            if (view == null) {
                return;
            }
            audit.record(view.tenantId(), view.principalId(), "moss-node", view.nodeId(),
                    PortalEventType.NODE_PROXY_DENIED,
                    "{\"code\":\"" + (code == null ? "E_INTERNAL" : code) + "\"}");
        } catch (RuntimeException ignored) {
            // 审计失败不遮蔽代理拒绝响应。
        }
    }

    private ViewHolder view(HttpServletRequest request) {
        String cookieHeader = request.getHeader("Cookie");
        NodeEmbedTicketService.View view = NodeEmbedTicketService.resolveCookie(cookieHeader, tickets);
        if (view == null) {
            throw new NodeException("E_NODE_VIEW_REQUIRED", "节点会话已过期，请重新打开");
        }
        String host = request.getHeader("Host");
        NodeOriginResolver.Origin origin = origins.resolveHost(host);
        String hostNodeId = origin.nodeIdOrNull();
        if (hostNodeId != null && !hostNodeId.startsWith("nd-")) {
            hostNodeId = "nd-" + hostNodeId;
        }
        if (hostNodeId != null && !hostNodeId.equals(view.nodeId())) {
            throw new NodeException(NodeException.ACCESS_DENIED, "节点上下文不匹配");
        }
        return new ViewHolder(view, view.nodeId());
    }

    private static final class ViewHolder {
        final NodeEmbedTicketService.View view;
        final String nodeId;

        ViewHolder(NodeEmbedTicketService.View view, String nodeId) {
            this.view = view;
            this.nodeId = nodeId;
        }
    }

    private static final class StreamError {
        final String code;
        final String message;

        StreamError(String code, String message) {
            this.code = code == null ? "E_FILE_FAILED" : code;
            this.message = message == null ? "下载失败" : message;
        }
    }

    private static final class EndMarker {
    }

    private static final Object END = new EndMarker();

    private static String normalizeFileError(String raw) {
        if (raw == null || raw.isBlank()) {
            return "E_FILE_FAILED";
        }
        return switch (raw) {
            case "E_PROJECT_DIR_TRAVERSAL", "E_PROJECT_DIR_SYMLINK",
                 "E_PROJECT_DIR_OUTSIDE_HOME", "E_PROJECT_DIR_ABSOLUTE",
                 "E_PATH_ESCAPE" -> "E_PATH_ESCAPE";
            default -> raw;
        };
    }

    private static int nodeStatus(String code) {
        return switch (code) {
            case NodeException.NOT_FOUND, "E_FILE_NOT_FOUND" -> 404;
            case "E_ORIGIN_DENIED", "E_NODE_VIEW_INVALID", "E_NODE_VIEW_REQUIRED" -> 401;
            case NodeException.ACCESS_DENIED, NodeException.REVOKED,
                 "E_PERMISSION", "E_PATH_ESCAPE" -> 403;
            case NodeException.INCOMPATIBLE -> 409;
            case NodeException.OFFLINE, "E_PROXY_INVALID", NodeException.UNAVAILABLE,
                    NodeException.DEFAULT_UNAVAILABLE, "E_NODE_OVERLOAD" -> 503;
            case "E_REQUEST_TOO_LARGE" -> 413;
            default -> 400;
        };
    }

    private static void writeJson(HttpServletResponse response, int status, Map<String, Object> body)
            throws IOException {
        if (response.isCommitted()) {
            return;
        }
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(NodeJson.write(body));
    }
}
