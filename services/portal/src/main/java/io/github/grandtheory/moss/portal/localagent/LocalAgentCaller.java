package io.github.grandtheory.moss.portal.localagent;

import java.util.List;
import java.util.function.Consumer;

import cn.grandtheory.lattice.sdk.model.AgentDescriptor;
import cn.grandtheory.lattice.sdk.model.AgentEvent;
import cn.grandtheory.lattice.sdk.model.AgentRelation;
import cn.grandtheory.lattice.sdk.model.OperationSummary;
import cn.grandtheory.lattice.sdk.model.RelationType;

/** Portal 服务端持有 caller token 的 Lattice 只读客户端端口（便于测试替身）。 */
public interface LocalAgentCaller {

    List<AgentRelation> relations(String agentId, RelationType type);

    AgentDescriptor describe(String agentId);

    List<OperationSummary> help(String agentId);

    LocalAgentStream streamEvents(String agentId, String streamId, long sinceSeq,
                                  Consumer<AgentEvent> listener);
}
