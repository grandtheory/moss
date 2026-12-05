package io.github.grandtheory.moss.portal.security;

import java.io.IOException;
import java.util.Locale;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.AuthenticationException;
import org.springframework.security.oauth2.core.OAuth2AuthenticationException;
import org.springframework.security.web.authentication.AuthenticationFailureHandler;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 登录失败：审计稳定原因码，准入类去 403，其它去错误页。 */
public final class MossAuthenticationFailureHandler implements AuthenticationFailureHandler {

    private static final Logger log = LoggerFactory.getLogger(MossAuthenticationFailureHandler.class);

    private final MossPortalProperties properties;
    private final PortalAuditService audit;

    public MossAuthenticationFailureHandler(
            MossPortalProperties properties, PortalAuditService audit) {
        this.properties = properties;
        this.audit = audit;
    }

    @Override
    public void onAuthenticationFailure(
            HttpServletRequest request, HttpServletResponse response,
            AuthenticationException exception) throws IOException, ServletException {
        String code = "login_failed";
        if (exception instanceof OAuth2AuthenticationException oauth2
                && oauth2.getError().getErrorCode() != null) {
            code = oauth2.getError().getErrorCode().toLowerCase(Locale.ROOT);
        }
        try {
            audit.record(
                    properties.tenantId(), null, "grandtheory", null,
                    PortalEventType.LOGIN_DENIED, sanitize(code));
        } catch (RuntimeException failure) {
            log.error("portal login-denied audit failed", failure);
        }
        if ("access_denied".equals(code) || "invalid_grant".equals(code)) {
            response.sendRedirect(request.getContextPath() + "/403");
        } else {
            response.sendRedirect(request.getContextPath() + "/error?code=" + sanitize(code));
        }
    }

    private static String sanitize(String code) {
        String cleaned = code.replaceAll("[^a-z0-9_]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }
}
