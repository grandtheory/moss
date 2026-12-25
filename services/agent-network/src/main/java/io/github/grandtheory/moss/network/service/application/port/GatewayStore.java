package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentGateway;
import java.util.List;
import java.util.Optional;

public interface GatewayStore {
    void save(AgentGateway gateway);
    void update(AgentGateway gateway);
    Optional<AgentGateway> find(String gatewayId);
    List<AgentGateway> list();
}
