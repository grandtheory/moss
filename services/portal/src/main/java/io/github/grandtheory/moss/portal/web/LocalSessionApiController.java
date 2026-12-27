package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import io.github.grandtheory.moss.application.LocalSessionService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;
import tools.jackson.databind.json.JsonMapper;

/** 本地会话 Portal 同源 BFF：catalog/context/stream/rpc/read/archive/delete。 */
@RestController
@RequestMapping("/portal/api/local-sessions")
public class LocalSessionApiController {

    private static final JsonMapper MAPPER = JsonMapper.builder().build();

    private final LocalSessionService localSessions;
    private final MossPortalProperties properties;

    public LocalSessionApiController(LocalSessionService localSessions,
                                     MossPortalProperties properties) {
        this.localSessions = localSessions;
        this.properties = properties;
    }

    @GetMapping("/catalog")
    public Map<String, Object> catalog(@AuthenticationPrincipal MossOidcUser user) {
        MossOidcUser who = requireUser(user);
        return localSessions.catalog(who.identity().tenant().tenantId(),
                who.identity().principal().principalId());
    }

    @GetMapping("/{sessionId}/context")
    public Map<String, Object> context(@AuthenticationPrincipal MossOidcUser user,
                                       @PathVariable String sessionId) {
        MossOidcUser who = requireUser(user);
        return localSessions.context(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId);
    }

    @PostMapping("/{sessionId}/rpc")
    public Map<String, Object> rpc(@AuthenticationPrincipal MossOidcUser user,
                                   @PathVariable String sessionId,
                                   @RequestBody(required = false) Map<String, Object> body,
                                   HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String method = body == null || body.get("method") == null ? null : body.get("method").toString();
        Map<String, Object> payload = asMap(body == null ? null : body.get("request"));
        return localSessions.rpc(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId, method, payload);
    }

    @PostMapping("/{sessionId}/read")
    public Map<String, Object> read(@AuthenticationPrincipal MossOidcUser user,
                                    @PathVariable String sessionId,
                                    @RequestBody(required = false) Map<String, Object> body,
                                    HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        long seq = body != null && body.get("seq") instanceof Number number ? number.longValue() : 0L;
        return localSessions.read(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId, seq);
    }

    @PostMapping("/{sessionId}/archive")
    public Map<String, Object> archive(@AuthenticationPrincipal MossOidcUser user,
                                       @PathVariable String sessionId,
                                       HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        return localSessions.archive(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId, true);
    }

    @PostMapping("/{sessionId}/unarchive")
    public Map<String, Object> unarchive(@AuthenticationPrincipal MossOidcUser user,
                                         @PathVariable String sessionId,
                                         HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        return localSessions.archive(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId, false);
    }

    @DeleteMapping("/{sessionId}")
    public Map<String, Object> delete(@AuthenticationPrincipal MossOidcUser user,
                                      @PathVariable String sessionId,
                                      HttpServletRequest request) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        localSessions.delete(who.identity().tenant().tenantId(),
                who.identity().principal().principalId(), sessionId);
        return Map.of("ok", true);
    }

    /** NDJSON 帧流：`{type:'frame',value}` / `{type:'error',error}` / `{type:'end'}`。 */
    @PostMapping("/{sessionId}/stream")
    public void stream(@AuthenticationPrincipal MossOidcUser user,
                       @PathVariable String sessionId,
                       @RequestBody(required = false) Map<String, Object> body,
                       HttpServletRequest request, HttpServletResponse response) throws IOException {
        MossOidcUser who = requireUser(user);
        requireOrigin(request);
        String tenantId = who.identity().tenant().tenantId();
        String principalId = who.identity().principal().principalId();
        String method = body == null || body.get("method") == null
                ? "follow" : body.get("method").toString();
        Map<String, Object> payload = asMap(body == null ? null : body.get("request"));
        // 先校验归属/在线，失败时交给异常处理器返回 JSON。
        localSessions.authorize(tenantId, principalId, sessionId);
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<String> streamId = new AtomicReference<>();
        response.setStatus(200);
        response.setContentType("application/x-ndjson");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        Object lock = new Object();
        {
            NodeFrameStreamSink sink = new NodeFrameStreamSink() {
                @Override
                public void onItem(Map<String, Object> frame) {
                    Map<String, Object> line = new LinkedHashMap<>();
                    line.put("type", "frame");
                    line.put("value", frame.get("value"));
                    writeLine(response, line, lock);
                }

                @Override
                public void onError(Map<String, Object> frame) {
                    Map<String, Object> error = new LinkedHashMap<>();
                    error.put("code", frame.get("code") == null ? "E_LOCAL_DSH_DISCONNECTED"
                            : frame.get("code").toString());
                    error.put("message", frame.get("message") == null
                            ? "与本地节点的连接中断。" : frame.get("message").toString());
                    error.put("details", frame.get("details") instanceof Map<?, ?> map
                            ? map : Map.of());
                    writeLine(response, Map.of("type", "error", "error", error), lock);
                    done.countDown();
                }

                @Override
                public void onEnd(Map<String, Object> frame) {
                    writeLine(response, Map.of("type", "end"), lock);
                    done.countDown();
                }
            };
            try {
                streamId.set(localSessions.openStream(tenantId, principalId, sessionId,
                        method, payload, sink));
            } catch (NodeException failure) {
                if (!response.isCommitted()) {
                    throw failure;
                }
                writeLine(response, Map.of("type", "error", "error", Map.of(
                        "code", failure.code(), "message", failure.getMessage())), lock);
                done.countDown();
            }
            try {
                // 长流保持到结束/取消；仅等待，不主动超时。
                while (!done.await(5, TimeUnit.MINUTES)) {
                    if (response.isCommitted()) {
                        response.getOutputStream().flush();
                    }
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException disconnected) {
                if (streamId.get() != null) {
                    localSessions.cancelStream(tenantId, principalId, sessionId, streamId.get());
                }
            } finally {
                if (streamId.get() != null) {
                    try {
                        localSessions.cancelStream(tenantId, principalId, sessionId, streamId.get());
                    } catch (RuntimeException ignored) {
                    }
                }
            }
        }
    }

    private static void writeLine(HttpServletResponse response, Map<String, Object> line,
                                  Object lock) {
        try {
            synchronized (lock) {
                response.getOutputStream().write(
                        (MAPPER.writeValueAsString(line) + "\n").getBytes(StandardCharsets.UTF_8));
                response.getOutputStream().flush();
            }
        } catch (IOException ignored) {
        }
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

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            map.forEach((k, v) -> out.put(String.valueOf(k), v));
            return out;
        }
        return new LinkedHashMap<>();
    }
}
