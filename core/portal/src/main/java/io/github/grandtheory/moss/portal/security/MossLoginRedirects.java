package io.github.grandtheory.moss.portal.security;

import java.io.IOException;
import java.util.regex.Pattern;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;

/**
 * 三个登录入口（未登录、refresh 失败、绝对超时）共用的一次登录启动逻辑。
 *
 * <p>登录落点只从请求路径推导，且只允许 {@code /} 与 {@code /portal} 两个白名单值；
 * 通知目标会话只接受校验通过的 {@code moss_open_session} 参数并存入会话属性，不拼进重定向地址。
 */
public final class MossLoginRedirects {

    private static final Pattern OPEN_SESSION = Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private MossLoginRedirects() {
    }

    public static void beginLogin(HttpServletRequest request, HttpServletResponse response)
            throws IOException {
        HttpSession session = request.getSession(true);
        String openSession = request.getParameter("moss_open_session");
        if (openSession != null && OPEN_SESSION.matcher(openSession).matches()
                && session.getAttribute(MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN) == null) {
            session.setAttribute(
                    MossSessionAttributes.OPEN_SESSION_AFTER_LOGIN, openSession);
        }
        session.setAttribute(MossSessionAttributes.LOGIN_TARGET, target(request));
        session.setAttribute(MossSessionAttributes.SILENT_LOGIN, Boolean.TRUE);
        session.removeAttribute(MossSessionAttributes.SILENT_ATTEMPTED);
        response.sendRedirect(request.getContextPath() + "/oauth2/authorization/grandtheory");
    }

    static String target(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        String path = uri;
        if (uri != null && context != null && !context.isEmpty() && uri.startsWith(context)) {
            path = uri.substring(context.length());
        }
        return "/portal".equals(path) || "/portal/".equals(path) ? "/portal" : "/";
    }
}
