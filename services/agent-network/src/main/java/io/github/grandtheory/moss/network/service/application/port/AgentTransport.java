package io.github.grandtheory.moss.network.service.application.port;

import io.github.grandtheory.moss.network.service.domain.CommandFrame;
import io.github.grandtheory.moss.network.service.domain.ResultNotice;
import io.github.grandtheory.moss.network.service.domain.RouteTarget;
import java.util.Optional;

public interface AgentTransport {
    Optional<RouteTarget> resolve(String agentId);
    void send(CommandFrame frame, RouteTarget target);
    void deliverResultToSource(String sourceAgentId, ResultNotice notice);
}
