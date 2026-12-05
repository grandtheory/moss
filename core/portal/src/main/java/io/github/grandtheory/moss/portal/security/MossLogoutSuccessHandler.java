package io.github.grandtheory.moss.portal.security;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

/** 只清 Moss 会话；不调用 Grand Theory logout，也不停 Host。 */
public final class MossLogoutSuccessHandler implements LogoutSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(MossLogoutSuccessHandler.class);

    private final MossPortalProperties properties;
    private final PortalAuditService audit;

    public MossLogoutSuccessHandler(
            MossPortalProperties properties, PortalAuditService audit) {
        this.properties = properties;
        this.audit = audit;
    }

    @Override
    public void onLogoutSuccess(
            HttpServletRequest request, HttpServletResponse response,
            Authentication authentication) throws IOException {
        if (authentication != null
                && authentication.getPrincipal() instanceof MossOidcUser user) {
            try {
                audit.record(
                        properties.tenantId(), user.identity().principal().principalId(),
                        "grandtheory", user.getName(), PortalEventType.LOGOUT, null);
            } catch (RuntimeException failure) {
                log.error("portal logout audit failed", failure);
            }
        }
        response.sendRedirect(request.getContextPath() + "/logged-out");
    }
}
