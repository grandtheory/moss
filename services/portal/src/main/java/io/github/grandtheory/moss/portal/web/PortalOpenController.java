package io.github.grandtheory.moss.portal.web;

import java.io.IOException;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import io.github.grandtheory.moss.portal.security.MossLoginRedirects;
import io.github.grandtheory.moss.portal.security.MossOidcUser;
import io.github.grandtheory.moss.portal.security.MossSessionAttributes;

/** 通知点击入口：校验会话 id，未登录时保留目标到登录成功之后。 */
@Controller
public class PortalOpenController {

    private static final Pattern SESSION_ID = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    @GetMapping("/portal/open")
    public void open(@RequestParam(value = "session", required = false) String session,
                     @AuthenticationPrincipal MossOidcUser user,
                     HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        if (session == null || !SESSION_ID.matcher(session).matches()) {
            response.sendError(HttpServletResponse.SC_BAD_REQUEST, "invalid session");
            return;
        }
        if (user == null) {
            request.getSession(true).setAttribute(
                    MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN, session);
            MossLoginRedirects.beginLogin(request, response);
            return;
        }
        response.sendRedirect(request.getContextPath()
                + "/?moss_open_session=" + NotificationHttp.encode(session));
    }
}
