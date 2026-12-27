package io.github.grandtheory.moss.portal.localagent;

import java.util.LinkedHashMap;
import java.util.Map;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** 浏览器只读 BFF：全部同源 GET，不提供写/登记/绑定/凭据端点。 */
@RestController
@RequestMapping("/portal/local-agents/api")
public class LocalAgentApiController {

    private static final String NO_STORE = "no-store";

    private final LocalAgentService service;
    private final LocalAgentSseService sse;
    private final MossPortalProperties portalProperties;

    public LocalAgentApiController(LocalAgentService service, LocalAgentSseService sse,
                                   MossPortalProperties portalProperties) {
        this.service = service;
        this.sse = sse;
        this.portalProperties = portalProperties;
    }

    @GetMapping("/projects")
    public ResponseEntity<LocalAgentViews.ProjectsResponse> projects(
            @AuthenticationPrincipal MossOidcUser user) {
        Principal principal = principal(user);
        return json(service.projects(principal.tenantId(), principal.principalId()));
    }

    @GetMapping("/agents/{agentId}")
    public ResponseEntity<LocalAgentViews.AgentInfoResponse> agentInfo(
            @AuthenticationPrincipal MossOidcUser user, @PathVariable String agentId) {
        Principal principal = principal(user);
        return json(service.agentInfo(principal.tenantId(), principal.principalId(), agentId));
    }

    @GetMapping("/agents/{agentId}/projects/{projectId}")
    public ResponseEntity<LocalAgentViews.ProjectDetailResponse> project(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String agentId, @PathVariable String projectId) {
        Principal principal = principal(user);
        return json(service.projectDetail(
                principal.tenantId(), principal.principalId(), agentId, projectId));
    }

    @GetMapping("/agents/{agentId}/projects/{projectId}/sessions")
    public ResponseEntity<LocalAgentViews.Page<LocalAgentViews.SessionDto>> sessions(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String agentId, @PathVariable String projectId,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        Principal principal = principal(user);
        return json(service.sessions(principal.tenantId(), principal.principalId(),
                agentId, projectId, cursor, limit));
    }

    @GetMapping("/agents/{agentId}/projects/{projectId}/todos")
    public ResponseEntity<LocalAgentViews.Page<LocalAgentViews.TodoDto>> todos(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String agentId, @PathVariable String projectId,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String cursor,
            @RequestParam(required = false) Integer limit) {
        Principal principal = principal(user);
        return json(service.todos(principal.tenantId(), principal.principalId(),
                agentId, projectId, state, cursor, limit));
    }

    @GetMapping("/agents/{agentId}/sessions/{sessionId}")
    public ResponseEntity<LocalAgentViews.SessionDetailResponse> session(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String agentId, @PathVariable String sessionId) {
        Principal principal = principal(user);
        return json(service.sessionDetail(
                principal.tenantId(), principal.principalId(), agentId, sessionId));
    }

    @GetMapping("/agents/{agentId}/streams/{streamId}/events")
    public SseEmitter stream(
            @AuthenticationPrincipal MossOidcUser user,
            @PathVariable String agentId,
            @PathVariable String streamId,
            @RequestParam(required = false) Long sinceSeq,
            @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId,
            HttpServletResponse response) {
        Principal principal = principal(user);
        LocalAgentSseService.validateStreamId(streamId);
        long querySeq = sinceSeq == null ? 0L : sinceSeq;
        long headerSeq = parseLastEventId(lastEventId);
        if (querySeq < 0) {
            throw LocalAgentException.validation("sinceSeq 不合法");
        }
        long cursor = Math.max(querySeq, headerSeq);
        return sse.open(principal.tenantId(), principal.principalId(), agentId,
                streamId, cursor, response);
    }

    @RequestMapping(value = "/**", method = RequestMethod.GET)
    public ResponseEntity<Map<String, Object>> fallback() {
        return error(LocalAgentErrorCode.NOT_FOUND, "接口不存在", HttpStatus.NOT_FOUND);
    }

    /** 非 GET 的 BFF 请求先校验同源 Origin，再统一返回 JSON 405；避免落到 /portal/** 重定向。 */
    @RequestMapping(value = "/**", method = {
            RequestMethod.POST, RequestMethod.PUT, RequestMethod.PATCH, RequestMethod.DELETE})
    public ResponseEntity<Map<String, Object>> methodNotAllowed(HttpServletRequest request) {
        if (!sameOrigin(request)) {
            return error(LocalAgentErrorCode.FORBIDDEN, "跨源请求被拒绝", HttpStatus.FORBIDDEN);
        }
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE)
                .header(HttpHeaders.ALLOW, "GET")
                .body(errorBody(LocalAgentErrorCode.METHOD_NOT_ALLOWED, "仅支持只读 GET 请求"));
    }

    private boolean sameOrigin(HttpServletRequest request) {
        if (portalProperties == null) {
            return false;
        }
        String base = portalProperties.baseUrl();
        if (base == null || base.isBlank()) {
            return false;
        }
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        String origin = request.getHeader("Origin");
        return origin != null && origin.equals(base);
    }

    private static ResponseEntity<Map<String, Object>> error(
            LocalAgentErrorCode code, String message, HttpStatus status) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE)
                .body(errorBody(code, message));
    }

    private static Map<String, Object> errorBody(LocalAgentErrorCode code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code.wire());
        error.put("message", message);
        error.put("retryable", code.retryable());
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("error", error);
        return body;
    }

    private static Principal principal(MossOidcUser user) {
        if (user == null) {
            throw new LocalAgentException(LocalAgentErrorCode.FORBIDDEN, "未登录");
        }
        return user.identity().principal();
    }

    private static long parseLastEventId(String value) {
        if (value == null || value.isBlank()) {
            return 0L;
        }
        try {
            long parsed = Long.parseLong(value.trim());
            if (parsed < 0) {
                throw LocalAgentException.validation("Last-Event-ID 不合法");
            }
            return parsed;
        } catch (NumberFormatException invalid) {
            throw LocalAgentException.validation("Last-Event-ID 不合法");
        }
    }

    private static <T> ResponseEntity<T> json(T body) {
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.CACHE_CONTROL, NO_STORE)
                .body(body);
    }
}
