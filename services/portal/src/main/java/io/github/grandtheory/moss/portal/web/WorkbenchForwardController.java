package io.github.grandtheory.moss.portal.web;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.RequestMapping;

/**
 * 把根路径下的 DSH 请求内部转发到 {@code /workbench} 反代。
 *
 * <p>浏览器地址栏保持 Moss 根路径；DSH 的 {@code <base href="./">} 与相对资源
 * 因此都落在同一 origin 的根下。Moss 自己的页面有更具体的映射，不会被这里截走。
 */
@Controller
public class WorkbenchForwardController {

    @RequestMapping(value = "/**", headers = "!Upgrade")
    public void forward(HttpServletRequest request, HttpServletResponse response)
            throws ServletException, IOException {
        String path = request.getRequestURI().substring(request.getContextPath().length());
        if (isMossPath(path)) {
            response.sendError(HttpServletResponse.SC_NOT_FOUND);
            return;
        }
        request.getRequestDispatcher("/workbench" + path).forward(request, response);
    }

    /** 与 CSRF 的 DSH 判定使用同一组 Moss 保留前缀，避免未知的 Moss 子路径被反代。 */
    private static boolean isMossPath(String path) {
        for (String own : new String[]{
                "/portal", "/oauth2", "/login", "/logout", "/error", "/403",
                "/logged-out", "/app", "/portal.css", "/favicon.ico",
                "/manifest.webmanifest", "/icons", "/.well-known/assetlinks.json"}) {
            if (path.equals(own) || path.startsWith(own + "/")) {
                return true;
            }
        }
        return false;
    }
}
