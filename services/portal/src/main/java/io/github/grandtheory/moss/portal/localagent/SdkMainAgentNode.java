package io.github.grandtheory.moss.portal.localagent;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

import cn.grandtheory.lattice.sdk.model.CommandOptions;
import cn.grandtheory.lattice.sdk.model.CommandOutcome;
import cn.grandtheory.lattice.sdk.node.LatticeNode;
import cn.grandtheory.lattice.sdk.node.NodeState;

/** 生产 Main Agent 节点：直接委托 SDK {@link LatticeNode}。 */
public final class SdkMainAgentNode implements MainAgentNode {

    private final LatticeNode node;

    public SdkMainAgentNode(LatticeNode node) {
        this.node = node;
    }

    @Override
    public void start() {
        node.start();
    }

    @Override
    public boolean isEstablished() {
        return node.isEstablished();
    }

    @Override
    public NodeState state() {
        return node.state();
    }

    @Override
    public CompletableFuture<CommandOutcome> invoke(String targetAgentId, String operation,
                                                    Map<String, Object> args,
                                                    CommandOptions options) {
        return node.invoke(targetAgentId, operation, args, options);
    }

    @Override
    public void close() {
        node.close();
    }
}
