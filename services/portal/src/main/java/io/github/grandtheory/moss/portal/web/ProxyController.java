package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.host.HostNotReadyException;
import io.github.grandtheory.moss.portal.security.MossOidcUser;

/**
 * Host 数据面：内部前缀 `/workbench/**`。浏览器看到的是根路径，
 * 由 {@link WorkbenchForwardController} 转发进来；WebSocket 升级由 WebSocketConfig 接管。
 */
@Controller
public class ProxyController {

    private static final Logger log = LoggerFactory.getLogger(ProxyController.class);
    private static final Pattern OPEN_SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final ProxyService proxy;
    private final MossPortalProperties properties;

    public ProxyController(ProxyService proxy, MossPortalProperties properties) {
        this.proxy = proxy;
        this.properties = properties;
    }

    @RequestMapping(value = "/workbench/**", headers = "!Upgrade")
    public void proxy(
            HttpServletRequest request, HttpServletResponse response,
            @AuthenticationPrincipal MossOidcUser user) throws IOException {
        if (user == null) {
            response.sendError(HttpServletResponse.SC_UNAUTHORIZED);
            return;
        }
        if (!originAllowed(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"origin_denied\"}");
            return;
        }
        String principalId = user.identity().principal().principalId();
        try {
            proxy.forward(principalId, request, response);
        } catch (HostNotReadyException notReady) {
            if (isPage(request)) {
                response.sendRedirect(request.getContextPath() + pageTarget(request, "/"));
            } else {
                response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE);
                response.setContentType("application/json;charset=UTF-8");
                response.getWriter().write(
                        "{\"error\":\"host_not_ready\",\"state\":\""
                                + notReady.status().state().name() + "\"}");
            }
        } catch (IllegalStateException | IOException failure) {
            log.warn("moss portal proxy failed principal={} method={} uri={}",
                    principalId, request.getMethod(), request.getRequestURI(), failure);
            if (!response.isCommitted()) {
                if (isPage(request)) {
                    response.sendRedirect(request.getContextPath()
                            + pageTarget(request, "/error?from=proxy"));
                } else {
                    response.setStatus(HttpServletResponse.SC_BAD_GATEWAY);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"error\":\"upstream_failed\"}");
                }
            }
        }
    }

    /** DSH 数据面关闭了 CSRF；非安全方法用同源 Origin 兜底。 */
    private boolean originAllowed(HttpServletRequest request) {
        String method = request.getMethod().toUpperCase(Locale.ROOT);
        if ("GET".equals(method) || "HEAD".equals(method)) {
            return true;
        }
        String origin = request.getHeader("Origin");
        String base = properties.baseUrl();
        if (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return origin != null && origin.equals(base);
    }

    private static String pageTarget(HttpServletRequest request, String base) {
        String openSession = request.getParameter("moss_open_session");
        if (openSession == null || !OPEN_SESSION.matcher(openSession).matches()) {
            return base;
        }
        String separator = base.contains("?") ? "&" : "?";
        return base + separator + "moss_open_session="
                + URLEncoder.encode(openSession, StandardCharsets.UTF_8);
    }

    private static boolean isPage(HttpServletRequest request) {
        String accept = request.getHeader("Accept");
        return "GET".equalsIgnoreCase(request.getMethod())
                && accept != null && accept.contains("text/html");
    }
}
