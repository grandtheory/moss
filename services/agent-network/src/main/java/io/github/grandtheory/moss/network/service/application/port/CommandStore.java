package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.AgentCommand;
import io.github.grandtheory.moss.network.service.domain.CommandStatus;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface CommandStore {
    void save(AgentCommand command);
    /** Conditional non-terminal update; returns whether a row transitioned. */
    boolean update(AgentCommand command);
    Optional<AgentCommand> findById(String commandId);
    Optional<AgentCommand> findIdempotent(String sourceRef, String targetAgentId, String idempotencyKey);
    List<AgentCommand> findByIds(Collection<String> commandIds);
    /** Atomically completes non-terminal commands; returns ids that actually transitioned. */
    List<String> completeAll(Collection<String> commandIds, CommandStatus terminal, String resultRef,
                             String errorCode, Instant completedAt);

    List<AgentCommand> findExpired(Instant now);

    List<AgentCommand> list();
}
