package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentRelation;
import java.util.List;
import java.util.Optional;

public interface AgentRelationStore {
    void save(AgentRelation relation);
    void update(AgentRelation relation);
    Optional<AgentRelation> findById(String relationId);
    List<AgentRelation> list();
    List<AgentRelation> listByAgent(String agentId);
}
