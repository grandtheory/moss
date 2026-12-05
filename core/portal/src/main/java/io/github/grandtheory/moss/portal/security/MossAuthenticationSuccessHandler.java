package io.github.grandtheory.moss.portal.security;

import java.io.IOException;
import java.time.Instant;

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

/** 登录成功：写会话属性、审计、固定回 Moss 控制页 `/portal`。 */
public final class MossAuthenticationSuccessHandler implements AuthenticationSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(MossAuthenticationSuccessHandler.class);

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
        session.setAttribute(
                MossSessionAttributes.PRINCIPAL_ID, user.identity().principal().principalId());
        session.setAttribute(MossSessionAttributes.SUBJECT, user.getName());
        session.setAttribute(MossSessionAttributes.NAME, user.displayName());
        session.setAttribute(MossSessionAttributes.LOGIN_AT, Instant.now());
        try {
            audit.record(
                    properties.tenantId(), user.identity().principal().principalId(),
                    "grandtheory", user.getName(), PortalEventType.LOGIN_SUCCEEDED, null);
        } catch (RuntimeException failure) {
            log.error("portal login audit failed", failure);
        }
        response.sendRedirect(request.getContextPath() + "/portal");
    }
}
