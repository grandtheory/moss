package io.github.grandtheory.moss.network.service.adapter.security;

import io.github.grandtheory.moss.network.service.config.AgentNetworkProperties;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.HandlerInterceptor;

public final class AdminAuthInterceptor implements HandlerInterceptor {
    private final AgentNetworkProperties properties;

    public AdminAuthInterceptor(AgentNetworkProperties properties) {
        this.properties = properties;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws Exception {
        String configured = properties.getAdminToken();
        String provided = request.getHeader("X-Admin-Token");
        if (provided == null || provided.isBlank()) {
            provided = bearer(request.getHeader(HttpHeaders.AUTHORIZATION));
        }
        if (configured != null && !configured.isBlank() && provided != null
                && MessageDigest.isEqual(configured.getBytes(StandardCharsets.UTF_8),
                provided.getBytes(StandardCharsets.UTF_8))) {
            return true;
        }
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.getWriter().write(
                "{\"error\":{\"code\":\"E_UNAUTHORIZED\",\"message\":\"admin credential required\","
                        + "\"retryable\":false,\"correlationId\":null}}");
        return false;
    }

    private static String bearer(String header) {
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return null;
    }
}
