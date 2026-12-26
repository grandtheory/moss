package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.NodeBinding;

/** Principal × Node workspace binding；node_id 为主键，一个节点只绑定一个 Principal。 */
public interface NodeBindingStore {

    NodeBinding create(NodeBinding binding);

    Optional<NodeBinding> findByNodeId(String nodeId);

    List<NodeBinding> listByPrincipal(String tenantId, String principalId);
}
