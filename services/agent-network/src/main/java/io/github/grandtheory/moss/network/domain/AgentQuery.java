package io.github.grandtheory.moss.network.domain;

public record AgentQuery(
        String agentType,
        String capability,
        AgentHealth health,
        String cursor,
        int limit) {

    public AgentQuery {
        if (limit <= 0) {
            limit = 50;
        }
        if (limit > 100) {
            limit = 100;
        }
    }

    public static AgentQuery all() {
        return new AgentQuery(null, null, null, null, 50);
    }
}
