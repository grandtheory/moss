package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.NodeStore;
import io.github.grandtheory.moss.domain.Node;

public final class InMemoryNodeStore implements NodeStore {

    private final Map<String, Node> nodes = new ConcurrentHashMap<>();

    @Override
    public Node create(Node node) {
        synchronized (nodes) {
            if (nodes.containsKey(node.nodeId())) {
                throw new IllegalStateException("Node 已存在: " + node.nodeId());
            }
            boolean tokenTaken = nodes.values().stream()
                    .anyMatch(n -> n.tokenHash().equals(node.tokenHash()));
            if (tokenTaken) {
                throw new IllegalStateException("Node token 已被使用");
            }
            nodes.put(node.nodeId(), node);
            return node;
        }
    }

    @Override
    public Optional<Node> find(String nodeId) {
        return Optional.ofNullable(nodes.get(nodeId));
    }

    @Override
    public Optional<Node> findByTokenHash(String tokenHash) {
        return nodes.values().stream()
                .filter(n -> n.tokenHash().equals(tokenHash))
                .findFirst();
    }

    @Override
    public void update(Node node) {
        if (!nodes.containsKey(node.nodeId())) {
            throw new IllegalStateException("Node 不存在: " + node.nodeId());
        }
        nodes.put(node.nodeId(), node);
    }
}
