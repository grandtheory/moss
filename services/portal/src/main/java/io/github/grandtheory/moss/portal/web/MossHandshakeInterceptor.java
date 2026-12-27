package io.github.grandtheory.moss.portal.web;

import java.util.Map;

import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import io.github.grandtheory.moss.portal.security.MossOidcUser;

/** WebSocket 握手只接受已登录的 Moss 会话，并把 principalId 带进连接属性。 */
public final class MossHandshakeInterceptor implements HandshakeInterceptor {

    public static final String PRINCIPAL_ID = "moss.principalId";
    public static final String USER = "moss.user";

    @Override
    public boolean beforeHandshake(
            ServerHttpRequest request, ServerHttpResponse response,
            WebSocketHandler wsHandler, Map<String, Object> attributes) {
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof MossOidcUser user)) {
            return false;
        }
        attributes.put(PRINCIPAL_ID, user.identity().principal().principalId());
        attributes.put(USER, user);
        return true;
    }

    @Override
    public void afterHandshake(
            ServerHttpRequest request, ServerHttpResponse response,
            WebSocketHandler wsHandler, Exception exception) {
    }
}
