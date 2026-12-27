package io.github.grandtheory.moss.portal.web;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.grandtheory.moss.application.LocalFileService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;
import tools.jackson.databind.json.JsonMapper;

/** 本地只读文件 BFF：返回 DSH workspaceFiles 形状；无写入/上传/删除/重命名面。 */
@RestController
@RequestMapping("/portal/api/local-files/{sessionId}")
public class LocalFileApiController {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();
    private static final int MAX_BYTES = 8 * 1024 * 1024;

    private final LocalFileService localFiles;
    private final MossPortalProperties properties;

    public LocalFileApiController(LocalFileService localFiles, MossPortalProperties properties) {
        this.localFiles = localFiles;
        this.properties = properties;
    }

    @PostMapping("/list")
    public Map<String, Object> list(@AuthenticationPrincipal MossOidcUser user,
                                    @PathVariable String sessionId,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest request) throws IOException {
        return rpc(user, sessionId, "list", body, request);
    }

    @PostMapping("/stat")
    public Map<String, Object> stat(@AuthenticationPrincipal MossOidcUser user,
                                    @PathVariable String sessionId,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest request) throws IOException {
        return rpc(user, sessionId, "stat", body, request);
    }

    @PostMapping("/read")
    public Map<String, Object> read(@AuthenticationPrincipal MossOidcUser user,
                                    @PathVariable String sessionId,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest request) throws IOException {
        return rpc(user, sessionId, "read", body, request);
    }

    @PostMapping("/search")
    public Map<String, Object> search(@AuthenticationPrincipal MossOidcUser user,
                                      @PathVariable String sessionId,
                                      @RequestBody(required = false) Map<String, Object> body,
                                      HttpServletRequest request) throws IOException {
        return rpc(user, sessionId, "search", body, request);
    }

    private Map<String, Object> rpc(MossOidcUser user, String sessionId, String method,
                                    Map<String, Object> body, HttpServletRequest request)
            throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String nodeId = body == null || body.get("nodeId") == null ? null : body.get("nodeId").toString();
        Map<String, Object> params = new LinkedHashMap<>();
        if (body != null) {
            params.putAll(body);
            params.remove("nodeId");
        }
        String resolvedNode = nodeId != null ? nodeId : nodeIdOf(sessionId, who);
        return localFiles.rpc(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), resolvedNode, sessionId, method, params);
    }

    @PostMapping("/readBytes")
    public Map<String, Object> readBytes(@AuthenticationPrincipal MossOidcUser user,
                                         @PathVariable String sessionId,
                                         @RequestBody(required = false) Map<String, Object> body,
                                         HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String tenantId = who.identity().tenant().tenantId();
        String principalId = who.identity().principal().principalId();
        String nodeId = body == null || body.get("nodeId") == null ? null : body.get("nodeId").toString();
        if (nodeId == null) {
            nodeId = nodeIdOf(sessionId, who);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        if (body != null) {
            params.putAll(body);
            params.remove("nodeId");
        }
        CountDownLatch done = new CountDownLatch(1);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        AtomicReference<Map<String, Object>> error = new AtomicReference<>();
        AtomicReference<Map<String, Object>> endFrame = new AtomicReference<>();
        AtomicReference<String> streamId = new AtomicReference<>();
        String resolvedNode = nodeId;
        NodeFrameStreamSink sink = new NodeFrameStreamSink() {
            @Override
            public void onItem(Map<String, Object> frame) {
                if (frame.get("dataBase64") != null) {
                    byte[] piece = Base64.getDecoder().decode(frame.get("dataBase64").toString());
                    if (bytes.size() + piece.length > MAX_BYTES) {
                        error.set(Map.of("code", "workspace-file/too-large",
                                "message", "读取字节超出上限", "details", Map.of()));
                        if (streamId.get() != null) {
                            localFiles.cancelStream(tenantId, principalId, resolvedNode,
                                    sessionId, streamId.get());
                        }
                        done.countDown();
                        return;
                    }
                    bytes.writeBytes(piece);
                }
            }

            @Override
            public void onError(Map<String, Object> frame) {
                Map<String, Object> err = new LinkedHashMap<>();
                err.put("code", frame.get("code") == null ? "workspace-file/not-found"
                        : frame.get("code").toString());
                err.put("message", frame.get("message") == null ? "无法读取文件。"
                        : frame.get("message").toString());
                err.put("details", frame.get("details") instanceof Map<?, ?> map ? map : Map.of());
                error.set(err);
                done.countDown();
            }

            @Override
            public void onEnd(Map<String, Object> frame) {
                endFrame.set(frame);
                done.countDown();
            }
        };
        streamId.set(localFiles.openReadBytes(tenantId, principalId, resolvedNode, sessionId,
                params, sink));
        try {
            if (!done.await(2, TimeUnit.MINUTES)) {
                localFiles.cancelStream(tenantId, principalId, resolvedNode, sessionId,
                        streamId.get());
                return remoteError("workspace-file/not-found", "读取文件超时");
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        if (error.get() != null) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("ok", false);
            out.put("error", error.get());
            return out;
        }
        Map<String, Object> end = endFrame.get();
        if (end == null) {
            return remoteError("E_LOCAL_DSH_DISCONNECTED", "与本地节点的连接中断。");
        }
        Object statRaw = end.get("stat");
        Map<String, Object> value = new LinkedHashMap<>();
        if (statRaw instanceof Map<?, ?> stat) {
            stat.forEach((k, v) -> value.put(String.valueOf(k), v));
        }
        value.put("offset", end.get("offset") instanceof Number number ? number.longValue() : 0L);
        value.put("data", Base64.getEncoder().encodeToString(bytes.toByteArray()));
        value.put("eof", Boolean.TRUE.equals(end.get("eof")));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("value", value);
        return out;
    }

    @PostMapping("/changes")
    public void changes(@AuthenticationPrincipal MossOidcUser user,
                        @PathVariable String sessionId,
                        @RequestBody(required = false) Map<String, Object> body,
                        HttpServletRequest request, HttpServletResponse response) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String nodeId = body == null || body.get("nodeId") == null ? null : body.get("nodeId").toString();
        if (nodeId == null) {
            nodeId = nodeIdOf(sessionId, who);
        }
        localFiles.rpc(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), nodeId, sessionId, "stat",
                body == null ? Map.of() : body);
        response.setStatus(200);
        response.setContentType("application/x-ndjson");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        response.getOutputStream().write((MAPPER.writeValueAsString(
                Map.of("type", "frame", "value", Map.of("kind", "ready"))) + "\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        response.getOutputStream().write((MAPPER.writeValueAsString(Map.of("type", "end")) + "\n")
                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
        response.getOutputStream().flush();
    }

    private String nodeIdOf(String sessionId, MossOidcUser who) {
        // 由 LocalSessionService 的 context 解析归属；文件服务随后再校验 session/node 一致性。
        return who.identity() == null ? null : localFilesNode(sessionId, who);
    }

    private String localFilesNode(String sessionId, MossOidcUser who) {
        return localFiles.nodeOfSession(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId);
    }

    private static Map<String, Object> remoteError(String code, String message) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", Map.of("code", code, "message", message, "details", Map.of()));
        return out;
    }

    private void requireOrigin(HttpServletRequest request) {
        String origin = request.getHeader("Origin");
        String base = properties.baseUrl();
        if (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        if (origin == null || !origin.equals(base)) {
            throw new NodeException("E_ORIGIN_DENIED", "跨源请求被拒绝");
        }
    }

    private static MossOidcUser requireUser(MossOidcUser user) {
        if (user == null) {
            throw new NodeException(NodeException.ACCESS_DENIED, "未登录");
        }
        return user;
    }
}
