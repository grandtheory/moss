package io.github.grandtheory.moss.portal.security;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.AuthenticationException;
import org.springframework.security.web.AuthenticationEntryPoint;

/** HTML 去 Grand Theory；BFF API 直接 401，不把重定向当 JSON 返回。 */
public final class MossAuthenticationEntryPoint implements AuthenticationEntryPoint {

    @Override
    public void commence(
            HttpServletRequest request, HttpServletResponse response,
            AuthenticationException authException) throws IOException {
        if (wantsJson(request)) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"unauthorized\"}");
            return;
        }
        MossLoginRedirects.beginLogin(request, response);
    }

    static boolean wantsJson(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri != null && (uri.startsWith("/api/") || uri.startsWith("/portal/notifications/api/")
                || uri.startsWith("/portal/local-agents/api/") || uri.equals("/portal/local-agents/api")
                || uri.contains("/workbench/api/")
                // The browser fetches the web app manifest without credentials, so
                // a redirect would send every workbench load through the login flow.
                || uri.equals("/manifest.webmanifest"))) {
            return true;
        }
        String accept = request.getHeader("Accept");
        return accept != null && accept.contains("application/json");
    }
}
