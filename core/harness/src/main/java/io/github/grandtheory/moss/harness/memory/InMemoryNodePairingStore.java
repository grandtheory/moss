package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.NodePairingStore;
import io.github.grandtheory.moss.domain.NodePairingCode;

public final class InMemoryNodePairingStore implements NodePairingStore {

    private final Map<String, NodePairingCode> byId = new ConcurrentHashMap<>();

    @Override
    public NodePairingCode create(NodePairingCode code) {
        synchronized (byId) {
            if (byId.values().stream().anyMatch(c -> c.codeHash().equals(code.codeHash()))) {
                throw new IllegalStateException("配对码哈希冲突");
            }
            byId.put(code.pairingId(), code);
            return code;
        }
    }

    @Override
    public Optional<NodePairingCode> findByCodeHash(String codeHash) {
        return byId.values().stream()
                .filter(c -> c.codeHash().equals(codeHash))
                .findFirst();
    }

    @Override
    public java.util.List<NodePairingCode> listByPrincipal(String tenantId, String principalId) {
        return byId.values().stream()
                .filter(c -> c.tenantId().equals(tenantId) && c.principalId().equals(principalId))
                .sorted((a, b) -> b.createdAt().compareTo(a.createdAt()))
                .toList();
    }

    @Override
    public void update(NodePairingCode code) {
        if (!byId.containsKey(code.pairingId())) {
            throw new IllegalStateException("配对码不存在: " + code.pairingId());
        }
        byId.put(code.pairingId(), code);
    }

    @Override
    public boolean claim(String pairingId, java.time.Instant now, String nodeId) {
        synchronized (byId) {
            NodePairingCode existing = byId.get(pairingId);
            if (existing == null || existing.usedAt() != null
                    || existing.expiresAt() == null || !existing.expiresAt().isAfter(now)) {
                return false;
            }
            byId.put(pairingId, new NodePairingCode(existing.pairingId(), existing.tenantId(),
                    existing.principalId(), existing.workspaceId(), existing.codeHash(),
                    existing.expiresAt(), now, nodeId, existing.createdAt()));
            return true;
        }
    }
}
