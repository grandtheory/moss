package io.github.grandtheory.moss.network.application.port;

import io.github.grandtheory.moss.network.domain.AgentEvent;
import io.github.grandtheory.moss.network.domain.AgentEventSnapshot;
import io.github.grandtheory.moss.network.domain.CommandEnvelope;
import io.github.grandtheory.moss.network.domain.CommandOutcome;
import java.util.List;

public interface AgentTransport {

    CommandOutcome send(CommandEnvelope command);

    List<AgentEvent> events(String agentId, String streamId, long sinceSeq);

    AgentEventSnapshot snapshot(String agentId, String streamId, long sinceSeq);
}
