package io.github.grandtheory.moss.network.application.port;

import io.github.grandtheory.moss.network.domain.AgentDescriptor;
import io.github.grandtheory.moss.network.domain.AgentEvent;
import io.github.grandtheory.moss.network.domain.AgentEventSnapshot;
import io.github.grandtheory.moss.network.domain.CommandEnvelope;
import io.github.grandtheory.moss.network.domain.CommandOutcome;
import io.github.grandtheory.moss.network.domain.OperationDescriptor;
import java.util.List;
import java.util.Set;

/** 单个 Agent 实例的控制端口；v41 Fake，v42 DSH Adapter 复用同一契约。 */
public interface AgentEndpointControl {

    AgentDescriptor describe();

    List<OperationDescriptor> help(Set<String> effectiveActions);

    List<OperationDescriptor> operations();

    CommandOutcome execute(CommandEnvelope command);

    List<AgentEvent> events(String streamId, long sinceSeq);

    AgentEventSnapshot snapshot(String streamId, long sinceSeq);
}
