package io.github.grandtheory.moss.portal.node;

import java.util.Map;

import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

import io.github.grandtheory.moss.portal.security.MossOidcUser;
import io.github.grandtheory.moss.portal.web.MossHandshakeInterceptor;

/** `/api/remote.mux` 握手：母体 origin 走 OIDC，节点 origin 走 MOSS_NODE_VIEW cookie。 */
public class NodeAwareHandshakeInterceptor implements HandshakeInterceptor {

    public static final String NODE_VIEW = "moss.node.viewId";
    public static final String NODE_ID = "moss.node.id";
    public static final String TENANT_ID = "moss.node.tenantId";
    public static final String PRINCIPAL_ID = "moss.node.principalId";

    private final NodeOriginResolver origins;
    private final NodeEmbedTicketService tickets;

    public NodeAwareHandshakeInterceptor(NodeOriginResolver origins,
                                         NodeEmbedTicketService tickets) {
        this.origins = origins;
        this.tickets = tickets;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String host = request.getHeaders().getFirst("Host");
        NodeOriginResolver.Origin origin = origins.resolveHost(host);
        if (origin.nodeOrigin()) {
            String cookie = request.getHeaders().getFirst("Cookie");
            NodeEmbedTicketService.View view =
                    NodeEmbedTicketService.resolveCookie(cookie, tickets);
            if (view == null) {
                return false;
            }
            if (origin.nodeIdOrNull() != null) {
                String hostNodeId = origin.nodeIdOrNull().startsWith("nd-")
                        ? origin.nodeIdOrNull() : "nd-" + origin.nodeIdOrNull();
                if (!hostNodeId.equals(view.nodeId())) {
                    return false;
                }
            }
            attributes.put(NODE_VIEW, view.viewId());
            attributes.put(NODE_ID, view.nodeId());
            attributes.put(TENANT_ID, view.tenantId());
            attributes.put(PRINCIPAL_ID, view.principalId());
            return true;
        }
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();
        if (authentication == null
                || !(authentication.getPrincipal() instanceof MossOidcUser user)) {
            return false;
        }
        attributes.put(MossHandshakeInterceptor.PRINCIPAL_ID,
                user.identity().principal().principalId());
        attributes.put(MossHandshakeInterceptor.USER, user);
        return true;
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }
}
