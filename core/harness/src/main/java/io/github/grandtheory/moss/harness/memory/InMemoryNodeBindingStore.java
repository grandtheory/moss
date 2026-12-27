package io.github.grandtheory.moss.harness.memory;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.NodeBindingStore;
import io.github.grandtheory.moss.domain.NodeBinding;

public final class InMemoryNodeBindingStore implements NodeBindingStore {

    private final Map<String, NodeBinding> byNode = new ConcurrentHashMap<>();

    @Override
    public NodeBinding create(NodeBinding binding) {
        NodeBinding existing = byNode.putIfAbsent(binding.nodeId(), binding);
        if (existing != null) {
            throw new IllegalStateException("Node 已绑定: " + binding.nodeId());
        }
        return binding;
    }

    @Override
    public Optional<NodeBinding> findByNodeId(String nodeId) {
        return Optional.ofNullable(byNode.get(nodeId));
    }

    @Override
    public List<NodeBinding> listByPrincipal(String tenantId, String principalId) {
        return byNode.values().stream()
                .filter(b -> b.tenantId().equals(tenantId) && b.principalId().equals(principalId))
                .sorted(Comparator.comparing(NodeBinding::boundAt))
                .toList();
    }
}
