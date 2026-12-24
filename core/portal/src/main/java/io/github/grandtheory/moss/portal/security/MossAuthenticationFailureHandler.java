package io.github.grandtheory.moss.portal.security;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.regex.Pattern;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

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

    private static final Pattern OPEN_SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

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
        HttpSession session = request.getSession(false);
        boolean silent = session != null
                && Boolean.TRUE.equals(session.getAttribute(MossSessionAttributes.SILENT_LOGIN));
        boolean attempted = session != null
                && Boolean.TRUE.equals(session.getAttribute(MossSessionAttributes.SILENT_ATTEMPTED));
        if (silent && !attempted
                && ("login_required".equals(code)
                        || "interaction_required".equals(code)
                        || "consent_required".equals(code))) {
            // 静默探测失败是正常中间态：只回退一次普通授权，不审计成拒绝。
            session.removeAttribute(MossSessionAttributes.SILENT_LOGIN);
            session.setAttribute(MossSessionAttributes.SILENT_ATTEMPTED, Boolean.TRUE);
            response.sendRedirect(
                    request.getContextPath() + "/oauth2/authorization/grandtheory");
            return;
        }
        String openSession = session == null ? null
                : session.getAttribute(MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN)
                        instanceof String value ? value : null;
        if (session != null) {
            session.removeAttribute(MossSessionAttributes.LOGIN_TARGET);
            session.removeAttribute(MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN);
            session.removeAttribute(MossSessionAttributes.SILENT_LOGIN);
            session.removeAttribute(MossSessionAttributes.SILENT_ATTEMPTED);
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
            String location = "/error?code=" + sanitize(code);
            if (openSession != null && OPEN_SESSION.matcher(openSession).matches()) {
                location += "&moss_open_session="
                        + URLEncoder.encode(openSession, StandardCharsets.UTF_8);
            }
            response.sendRedirect(request.getContextPath() + location);
        }
    }

    private static String sanitize(String code) {
        String cleaned = code.replaceAll("[^a-z0-9_]", "_");
        return cleaned.length() > 64 ? cleaned.substring(0, 64) : cleaned;
    }
}
