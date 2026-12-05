package io.github.grandtheory.moss.portal.security;

import java.io.IOException;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.filter.OncePerRequestFilter;

import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 7 天绝对超时；Tomcat 的 idle timeout 只管空闲。 */
public final class MossSessionAbsoluteTimeoutFilter extends OncePerRequestFilter {

    private final MossPortalProperties properties;

    public MossSessionAbsoluteTimeoutFilter(MossPortalProperties properties) {
        this.properties = properties;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        HttpSession session = request.getSession(false);
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (session != null && authentication != null) {
            long age = System.currentTimeMillis() - session.getCreationTime();
            if (age > properties.sessionAbsolute().toMillis()) {
                try {
                    session.invalidate();
                } catch (IllegalStateException ignored) {
                    // 已经失效。
                }
                SecurityContextHolder.clearContext();
                if (MossAuthenticationEntryPoint.wantsJson(request)) {
                    response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
                    response.setContentType("application/json;charset=UTF-8");
                    response.getWriter().write("{\"error\":\"session_expired\"}");
                } else {
                    response.sendRedirect(
                            request.getContextPath() + "/oauth2/authorization/grandtheory");
                }
                return;
            }
        }
        filterChain.doFilter(request, response);
    }
}
