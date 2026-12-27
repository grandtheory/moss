package io.github.grandtheory.moss.portal.localagent;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import cn.grandtheory.lattice.sdk.model.CommandOptions;
import cn.grandtheory.lattice.sdk.model.CommandOutcome;
import cn.grandtheory.lattice.sdk.node.NodeState;

/** Main Agent 节点连接端口；生产实现直接包装 SDK LatticeNode。 */
public interface MainAgentNode extends AutoCloseable {

    void start();

    boolean isEstablished();

    NodeState state();

    CompletableFuture<CommandOutcome> invoke(String targetAgentId, String operation,
                                             Map<String, Object> args, CommandOptions options);

    @Override
    void close();
}
