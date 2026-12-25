package io.github.grandtheory.moss.network.service.config;

import io.github.grandtheory.moss.network.service.adapter.postgres.AgentNetworkDatabase;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.stereotype.Component;

@Component
public class AgentNetworkHealthIndicator implements HealthIndicator {
    private final AgentNetworkDatabase database;

    public AgentNetworkHealthIndicator(AgentNetworkDatabase database) {
        this.database = database;
    }

    @Override
    public Health health() {
        try {
            database.jdbc().queryForObject("SELECT 1", Integer.class);
            return Health.up().withDetail("database", "agent_network").build();
        } catch (RuntimeException exception) {
            return Health.down(exception).withDetail("database", "agent_network").build();
        }
    }
}
