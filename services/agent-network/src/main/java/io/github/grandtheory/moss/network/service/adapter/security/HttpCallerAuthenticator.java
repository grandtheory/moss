package io.github.grandtheory.moss.network.service.adapter.security;

import io.github.grandtheory.moss.network.service.application.port.CallerAuthenticator;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Entry-point authentication adapter. It verifies a caller token and derives an opaque
 * sourceRef; it never evaluates owner/Grant/Delegation/business authorization.
 */
public final class HttpCallerAuthenticator implements CallerAuthenticator {
    public static final String ANONYMOUS_SOURCE_REF = "anonymous";
    private final boolean allowAnonymous;
    private final Map<String, String> tokens;

    public HttpCallerAuthenticator(boolean allowAnonymous, Map<String, String> tokens) {
        this.allowAnonymous = allowAnonymous;
        this.tokens = tokens == null ? Map.of() : new LinkedHashMap<>(tokens);
    }

    @Override
    public String authenticate(String authorizationHeader, String explicitSourceRef) {
        if (authorizationHeader == null || authorizationHeader.isBlank()) {
            if (allowAnonymous) {
                return ANONYMOUS_SOURCE_REF;
            }
            throw new NetworkException(NetworkErrorCode.UNAUTHORIZED, "caller credential required");
        }
        String token = bearer(authorizationHeader);
        if (token == null || token.isBlank()) {
            throw new NetworkException(NetworkErrorCode.UNAUTHORIZED, "invalid authorization header");
        }
        String sourceRef = tokens.get(token);
        if (sourceRef == null || sourceRef.isBlank()) {
            // An invalid token must never downgrade to anonymous.
            throw new NetworkException(NetworkErrorCode.UNAUTHORIZED, "invalid caller credential");
        }
        return sourceRef;
    }

    private static String bearer(String header) {
        String trimmed = header.trim();
        if (trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) {
            return trimmed.substring(7).trim();
        }
        return null;
    }
}
