package io.github.grandtheory.moss.network.service.adapter.postgres;

public record AgentNetworkSettings(String jdbcUrl, String username, String password) {
    public AgentNetworkSettings {
        if (jdbcUrl == null || jdbcUrl.isBlank()) {
            throw new IllegalArgumentException("jdbcUrl is required");
        }
    }
}
