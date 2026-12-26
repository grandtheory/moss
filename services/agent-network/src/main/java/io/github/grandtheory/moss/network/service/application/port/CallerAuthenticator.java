package io.github.grandtheory.moss.network.service.application.port;

public interface CallerAuthenticator {
    String authenticate(String authorizationHeader, String explicitSourceRef);
}
