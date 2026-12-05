package io.github.grandtheory.moss.portal.security;

import java.io.IOException;
import java.time.Instant;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.client.OAuth2AuthorizeRequest;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClient;
import org.springframework.security.oauth2.client.OAuth2AuthorizedClientManager;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtValidationException;
import org.springframework.web.filter.OncePerRequestFilter;

/** access token 10 分钟；在过期前用 refresh token 静默续期，失败回登录入口。 */
public final class MossTokenRefreshFilter extends OncePerRequestFilter {

    private static final String REGISTRATION_ID = "grandtheory";

    private final OAuth2AuthorizedClientManager manager;
    private final MossAccessTokenValidator validator;

    public MossTokenRefreshFilter(
            OAuth2AuthorizedClientManager manager,
            MossAccessTokenValidator validator) {
        this.manager = manager;
        this.validator = validator;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof MossOidcUser user)
                || !needsRefresh(user)) {
            filterChain.doFilter(request, response);
            return;
        }
        OAuth2AuthorizeRequest authorizeRequest = OAuth2AuthorizeRequest
                .withClientRegistrationId(REGISTRATION_ID)
                .principal(authentication)
                .attributes(attributes -> {
                    attributes.put(HttpServletRequest.class.getName(), request);
                    attributes.put(HttpServletResponse.class.getName(), response);
                })
                .build();
        try {
            OAuth2AuthorizedClient client = manager.authorize(authorizeRequest);
            if (client == null || client.getAccessToken() == null) {
                expire(request, response);
                return;
            }
            Jwt refreshed = validator.validate(client.getAccessToken().getTokenValue());
            // Principal 是按 access token 的 sub 映射的；不能用 ID token 的 sub 比较。
            Jwt previous = user.accessToken();
            String expected = previous == null ? null : previous.getSubject();
            if (expected != null && !expected.equals(refreshed.getSubject())) {
                expire(request, response);
                return;
            }
            user.updateAccessToken(refreshed, blankToNull(refreshed.getClaimAsString("name")));
        } catch (JwtValidationException failure) {
            boolean denied = failure.getErrors().stream()
                    .anyMatch(error -> "access_denied".equals(error.getErrorCode()));
            if (denied) {
                deny(request, response);
            } else {
                expire(request, response);
            }
            return;
        } catch (RuntimeException failure) {
            expire(request, response);
            return;
        }
        filterChain.doFilter(request, response);
    }

    private static boolean needsRefresh(MossOidcUser user) {
        if (user.accessToken() == null || user.accessToken().getExpiresAt() == null) {
            return false;
        }
        return user.accessToken().getExpiresAt().isBefore(Instant.now().plusSeconds(60));
    }

    private static void expire(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        invalidate(request);
        if (MossAuthenticationEntryPoint.wantsJson(request)) {
            response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"session_expired\"}");
        } else {
            response.sendRedirect(request.getContextPath() + "/oauth2/authorization/grandtheory");
        }
    }

    /** 角色被撤：会话结束，但用户是已确认身份，只是没有权限。 */
    private static void deny(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        invalidate(request);
        if (MossAuthenticationEntryPoint.wantsJson(request)) {
            response.setStatus(HttpServletResponse.SC_FORBIDDEN);
            response.setContentType("application/json;charset=UTF-8");
            response.getWriter().write("{\"error\":\"access_denied\"}");
        } else {
            response.sendRedirect(request.getContextPath() + "/403");
        }
    }

    private static void invalidate(HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            try {
                session.invalidate();
            } catch (IllegalStateException ignored) {
                // 已经失效。
            }
        }
        SecurityContextHolder.clearContext();
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
