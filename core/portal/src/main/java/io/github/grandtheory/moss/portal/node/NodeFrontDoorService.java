package io.github.grandtheory.moss.portal.node;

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
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Service;

import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodeRegistryService;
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
            "accept", "accept-language", "content-type", "if-none-match", "if-modified-since",
            "range", "cache-control", "pragma", "x-requested-with", "last-event-id");
    private static final Set<String> RESPONSE_SKIP = Set.of(
            "set-cookie", "connection", "transfer-encoding", "keep-alive", "upgrade",
            "proxy-authenticate", "proxy-authorization", "te", "trailer", "content-length");

    private final NodeOriginResolver origins;
    private final NodeEmbedTicketService tickets;
    private final LocalFileService localFiles;
    private final NodeRegistryService registry;
    private final NodeProxyTunnel tunnel;
    private final MossPortalProperties properties;

    public NodeFrontDoorService(MossAssembly assembly, NodeOriginResolver origins,
                                NodeEmbedTicketService tickets, LocalFileService localFiles,
                                NodeProxyTunnel tunnel, MossPortalProperties properties) {
        this.origins = origins;
        this.tickets = tickets;
        this.localFiles = localFiles;
        this.registry = assembly.nodeRegistryService();
        this.tunnel = tunnel;
        this.properties = properties;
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
            handleProxy(request, response, path);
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
        BlockingQueue<Object> queue = new LinkedBlockingQueue<>();
        localFiles.download(holder.view.tenantId(), holder.view.principalId(), holder.nodeId,
                sessionId, path, new io.github.grandtheory.moss.application.port.NodeStreamSink() {
                    @Override
                    public void onChunk(byte[] data) {
                        queue.offer(data);
                    }

                    @Override
                    public void onEnd(long size) {
                        queue.offer(END);
                    }

                    @Override
                    public void onError(String code, String message) {
                        queue.offer(new StreamError(code, message));
                    }
                });
        Object first = queue.poll(20, TimeUnit.SECONDS);
        if (first == null) {
            throw new NodeException(NodeException.OFFLINE, "节点响应超时");
        }
        if (first instanceof StreamError error) {
            throw new NodeException(error.code, error.message);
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
            if (next instanceof StreamError error) {
                break;
            }
            if (next instanceof byte[] data) {
                out.write(data);
                out.flush();
            }
            next = queue.poll(60, TimeUnit.SECONDS);
            if (next == null) {
                break;
            }
        }
        out.flush();
    }

    private void handleProxy(HttpServletRequest request, HttpServletResponse response, String path)
            throws IOException, InterruptedException {
        ViewHolder holder = view(request);
        registry.requireUsable(holder.view.tenantId(), holder.view.principalId(),
                holder.nodeId);
        String query = request.getQueryString();
        Map<String, String> headers = new LinkedHashMap<>();
        java.util.Enumeration<String> names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            if (REQUEST_HEADERS.contains(name.toLowerCase(Locale.ROOT))) {
                headers.put(name, request.getHeader(name));
            }
        }
        byte[] body = readBody(request);
        NodeProxyTunnel.HttpHandle handle = tunnel.openHttp(
                holder.nodeId, request.getMethod().toUpperCase(Locale.ROOT), path, query,
                headers, body);
        try {
            long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
            NodeProxyTunnel.HttpEvent first = null;
            while (first == null && System.nanoTime() < deadline) {
                first = handle.next(500);
                if (!response.isCommitted() && first == null) {
                    // 继续等待响应头。
                }
            }
            if (first == null) {
                writeJson(response, 504, Map.of("error", "E_NODE_TIMEOUT"));
                handle.cancel();
                return;
            }
            if (first instanceof NodeProxyTunnel.Error error) {
                writeJson(response, 502, Map.of("error", error.code(),
                        "message", error.message()));
                return;
            }
            if (!(first instanceof NodeProxyTunnel.Start start)) {
                writeJson(response, 502, Map.of("error", "E_PROXY_INVALID"));
                return;
            }
            response.setStatus(start.status());
            for (Map.Entry<String, String> header : start.headers().entrySet()) {
                if (RESPONSE_SKIP.contains(header.getKey().toLowerCase(Locale.ROOT))) {
                    continue;
                }
                response.setHeader(header.getKey(), header.getValue());
            }
            boolean sse = start.headers().entrySet().stream().anyMatch(entry ->
                    entry.getKey().equalsIgnoreCase("content-type")
                            && entry.getValue().startsWith("text/event-stream"));
            if (sse) {
                response.setHeader("Cache-Control", "no-cache");
                response.setHeader("X-Accel-Buffering", "no");
            }
            OutputStream out = response.getOutputStream();
            if (!"HEAD".equalsIgnoreCase(request.getMethod())) {
                while (true) {
                    NodeProxyTunnel.HttpEvent event = handle.next(sse ? 60_000 : 30_000);
                    if (event == null) {
                        break;
                    }
                    if (event instanceof NodeProxyTunnel.Chunk chunk) {
                        out.write(chunk.data());
                        out.flush();
                    } else if (event instanceof NodeProxyTunnel.End) {
                        break;
                    } else if (event instanceof NodeProxyTunnel.Error) {
                        break;
                    }
                }
            }
            out.flush();
        } catch (IOException disconnected) {
            handle.cancel();
        }
    }

    private static byte[] readBody(HttpServletRequest request) throws IOException {
        if ("GET".equalsIgnoreCase(request.getMethod())
                || "HEAD".equalsIgnoreCase(request.getMethod())) {
            return new byte[0];
        }
        try (InputStream input = request.getInputStream()) {
            return input.readNBytes(32 * 1024 * 1024);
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

    private static int nodeStatus(String code) {
        return switch (code) {
            case NodeException.NOT_FOUND, "E_FILE_NOT_FOUND" -> 404;
            case NodeException.ACCESS_DENIED, "E_ORIGIN_DENIED", "E_NODE_VIEW_INVALID",
                    "E_NODE_VIEW_REQUIRED" -> 401;
            case NodeException.OFFLINE, "E_PROXY_INVALID", NodeException.UNAVAILABLE,
                    NodeException.DEFAULT_UNAVAILABLE -> 503;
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
