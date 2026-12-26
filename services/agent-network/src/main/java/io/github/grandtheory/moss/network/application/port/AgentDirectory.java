package io.github.grandtheory.moss.network.application.port;

import io.github.grandtheory.moss.network.domain.AgentInstance;
import java.util.List;
import java.util.Optional;

public interface AgentDirectory {

    void register(AgentInstance instance);

    void update(AgentInstance instance);

    Optional<AgentInstance> find(String agentId);

    List<AgentInstance> list();
}
