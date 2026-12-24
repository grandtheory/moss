package io.github.grandtheory.moss.portal.security;

import java.io.IOException;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.regex.Pattern;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.AuthenticationSuccessHandler;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/**
 * 登录成功：写会话属性、审计，并按本次登录是静默探测还是普通授权决定落点。
 *
 * <p>显式打开 `/portal` 的目标始终回 `/portal`；否则静默成功回 `/`（Host 自动启动），
 * 普通授权成功回 `/portal`。
 */
public final class MossAuthenticationSuccessHandler implements AuthenticationSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(MossAuthenticationSuccessHandler.class);

    private static final Pattern OPEN_SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final MossPortalProperties properties;
    private final PortalAuditService audit;

    public MossAuthenticationSuccessHandler(
            MossPortalProperties properties, PortalAuditService audit) {
        this.properties = properties;
        this.audit = audit;
    }

    @Override
    public void onAuthenticationSuccess(
            HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws IOException, ServletException {
        if (!(authentication.getPrincipal() instanceof MossOidcUser user)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN);
            return;
        }
        HttpSession session = request.getSession(true);
        String openSession = stringAttribute(
                session, MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN);
        session.removeAttribute(MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN);
        String target = stringAttribute(session, MossSessionAttributes.LOGIN_TARGET);
        boolean silent = Boolean.TRUE.equals(
                session.getAttribute(MossSessionAttributes.SILENT_LOGIN));
        boolean attempted = Boolean.TRUE.equals(
                session.getAttribute(MossSessionAttributes.SILENT_ATTEMPTED));
        session.removeAttribute(MossSessionAttributes.LOGIN_TARGET);
        session.removeAttribute(MossSessionAttributes.SILENT_LOGIN);
        session.removeAttribute(MossSessionAttributes.SILENT_ATTEMPTED);
        session.setAttribute(
                MossSessionAttributes.PRINCIPAL_ID, user.identity().principal().principalId());
        session.setAttribute(MossSessionAttributes.SUBJECT, user.getName());
        session.setAttribute(MossSessionAttributes.NAME, user.displayName());
        session.setAttribute(MossSessionAttributes.LOGIN_AT, Instant.now());
        try {
            audit.record(
                    properties.tenantId(), user.identity().principal().principalId(),
                    "grandtheory", user.getName(), PortalEventType.LOGIN_SUCCEEDED,
                    silent ? "silent" : attempted ? "fallback" : "manual");
        } catch (RuntimeException failure) {
            log.error("portal login audit failed", failure);
        }
        String landing = openSession != null && OPEN_SESSION.matcher(openSession).matches()
                ? "/?moss_open_session="
                        + URLEncoder.encode(openSession, StandardCharsets.UTF_8)
                : landing(target, silent);
        response.sendRedirect(request.getContextPath() + landing);
    }

    static String landing(String target, boolean silent) {
        if ("/portal".equals(target)) {
            return "/portal";
        }
        return silent ? "/" : "/portal";
    }

    private static String stringAttribute(HttpSession session, String name) {
        Object value = session.getAttribute(name);
        return value instanceof String text ? text : null;
    }
}
