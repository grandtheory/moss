package io.github.grandtheory.moss.portal.node;

import java.io.IOException;

import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/** 节点 origin 的 HTTP 入口：在 Spring Security/母体路由之前按 Host 分流。 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class NodeFrontDoorFilter implements Filter {

    private final NodeOriginResolver origins;
    private final NodeFrontDoorService frontDoor;

    public NodeFrontDoorFilter(NodeOriginResolver origins, NodeFrontDoorService frontDoor) {
        this.origins = origins;
        this.frontDoor = frontDoor;
    }

    @Override
    public void doFilter(ServletRequest servletRequest, ServletResponse servletResponse,
                         FilterChain chain) throws IOException, ServletException {
        if (!(servletRequest instanceof HttpServletRequest request)
                || !(servletResponse instanceof HttpServletResponse response)) {
            chain.doFilter(servletRequest, servletResponse);
            return;
        }
        String host = request.getHeader("Host");
        if (!origins.resolveHost(host).nodeOrigin()) {
            chain.doFilter(servletRequest, servletResponse);
            return;
        }
        // WebSocket 握手交给 Spring WebSocket（节点 cookie 在握手拦截器验证）。
        String upgrade = request.getHeader("Upgrade");
        if (upgrade != null && upgrade.equalsIgnoreCase("websocket")) {
            chain.doFilter(servletRequest, servletResponse);
            return;
        }
        frontDoor.handle(request, response);
    }
}
