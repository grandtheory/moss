package io.github.grandtheory.moss.network.service.domain;

public record RouteTarget(String connectionId, long epoch) {
    public RouteTarget {
        connectionId = Checks.text(connectionId, "connectionId");
        if (epoch <= 0) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "epoch must be positive");
        }
    }
}
