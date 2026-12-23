package io.github.grandtheory.moss.portal.security;

import java.io.IOException;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.LogoutSuccessHandler;

import io.github.grandtheory.moss.application.NotificationService;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;
import io.github.grandtheory.moss.portal.web.NotificationHttp;

/** 只清 Moss 会话；不调用 Grand Theory logout，也不停 Host。 */
public final class MossLogoutSuccessHandler implements LogoutSuccessHandler {

    private static final Logger log = LoggerFactory.getLogger(MossLogoutSuccessHandler.class);

    private final MossPortalProperties properties;
    private final PortalAuditService audit;
    private final NotificationService notifications;

    public MossLogoutSuccessHandler(
            MossPortalProperties properties, PortalAuditService audit) {
        this(properties, audit, null);
    }

    public MossLogoutSuccessHandler(
            MossPortalProperties properties, PortalAuditService audit,
            NotificationService notifications) {
        this.properties = properties;
        this.audit = audit;
        this.notifications = notifications;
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
            String deviceId = NotificationHttp.cookie(
                    request, NotificationHttp.DEVICE_COOKIE);
            if (deviceId != null && !deviceId.isBlank() && notifications != null) {
                try {
                    notifications.unbind(
                            user.identity().tenant().tenantId(),
                            user.identity().principal().principalId(), deviceId);
                } catch (RuntimeException failure) {
                    log.warn("portal logout unbind notification device failed", failure);
                }
            }
            // 始终下发清理 cookie，避免账号切换后旧 cookie 残留。
            response.addHeader(HttpHeaders.SET_COOKIE,
                    NotificationHttp.clearDeviceCookie(properties));
        }
        response.sendRedirect(request.getContextPath() + "/logged-out");
    }
}
