package io.github.grandtheory.moss.network.service.adapter.gateway;

import io.github.grandtheory.moss.network.service.application.CredentialService;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.util.Map;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.web.socket.WebSocketHandler;
import org.springframework.web.socket.server.HandshakeInterceptor;

public final class GatewayHandshakeInterceptor implements HandshakeInterceptor {
    public static final String ATTR_AGENT_ID = "agentId";
    public static final String ATTR_CREDENTIAL_ID = "credentialId";
    private final CredentialService credentials;

    public GatewayHandshakeInterceptor(CredentialService credentials) {
        this.credentials = credentials;
    }

    @Override
    public boolean beforeHandshake(ServerHttpRequest request, ServerHttpResponse response,
                                   WebSocketHandler wsHandler, Map<String, Object> attributes) {
        String header = request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
        String token = bearer(header);
        try {
            CredentialService.Authenticated authenticated = credentials.authenticate(token);
            attributes.put(ATTR_AGENT_ID, authenticated.agentId());
            attributes.put(ATTR_CREDENTIAL_ID, authenticated.credentialId());
            return true;
        } catch (NetworkException exception) {
            response.setStatusCode(HttpStatus.UNAUTHORIZED);
            return false;
        }
    }

    @Override
    public void afterHandshake(ServerHttpRequest request, ServerHttpResponse response,
                               WebSocketHandler wsHandler, Exception exception) {
    }

    public static String bearer(String header) {
        if (header == null) {
            return null;
        }
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return null;
    }
}
