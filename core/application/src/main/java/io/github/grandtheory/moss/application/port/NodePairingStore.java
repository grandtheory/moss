package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.NodePairingCode;

/** 一次性配对码存储；只存哈希。 */
public interface NodePairingStore {

    NodePairingCode create(NodePairingCode code);

    Optional<NodePairingCode> findByCodeHash(String codeHash);

    List<NodePairingCode> listByPrincipal(String tenantId, String principalId);

    void update(NodePairingCode code);
}
