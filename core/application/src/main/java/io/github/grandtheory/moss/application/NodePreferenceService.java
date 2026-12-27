package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.NodePreferenceStore;
import io.github.grandtheory.moss.domain.Node;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalNodePreference;

/** 新建项目默认节点偏好与节点解析优先级：显式 > 偏好 > server；偏好不可用不回退。 */
public final class NodePreferenceService {

    private final NodePreferenceStore store;
    private final NodeRegistryService registry;
    private final Clock clock;

    public NodePreferenceService(NodePreferenceStore store, NodeRegistryService registry,
                                 Clock clock) {
        this.store = store;
        this.registry = registry;
        this.clock = clock;
    }

    public record PreferenceView(String defaultNodeId, NodeRegistryService.NodeView unavailable) {
    }

    public PreferenceView get(String tenantId, String principalId) {
        Optional<PrincipalNodePreference> stored = store.find(tenantId, principalId);
        if (stored.isEmpty()) {
            return new PreferenceView(null, null);
        }
        String nodeId = stored.get().defaultNodeId();
        if (NodeRegistryService.SERVER_NODE_ID.equals(nodeId)) {
            return new PreferenceView(nodeId, null);
        }
        try {
            Node node = registry.requireOwnedNode(tenantId, principalId, nodeId);
            NodeStatus status = registry.statusOf(node);
            if (status != NodeStatus.ONLINE) {
                return new PreferenceView(nodeId, registry.view(node));
            }
            return new PreferenceView(nodeId, null);
        } catch (NodeException missing) {
            return new PreferenceView(nodeId, new NodeRegistryService.NodeView(
                    nodeId, nodeId, NodeStatus.REVOKED, "已撤销", null, null, null, null,
                    null, null, false, null));
        }
    }

    public String rawDefault(String tenantId, String principalId) {
        return store.find(tenantId, principalId)
                .map(PrincipalNodePreference::defaultNodeId).orElse(null);
    }

    public PreferenceView save(Principal principal, String rawNodeId) {
        String value = rawNodeId == null ? "" : rawNodeId.trim();
        if (value.isEmpty()) {
            store.delete(principal.tenantId(), principal.principalId());
            return new PreferenceView(null, null);
        }
        if (NodeRegistryService.SERVER_NODE_ID.equals(value)) {
            store.save(new PrincipalNodePreference(principal.tenantId(),
                    principal.principalId(), NodeRegistryService.SERVER_NODE_ID, clock.now()));
            return new PreferenceView(NodeRegistryService.SERVER_NODE_ID, null);
        }
        Node node = registry.findOwnedByNameOrId(principal.tenantId(),
                principal.principalId(), value);
        if (node == null) {
            throw new NodeException(NodeException.NOT_FOUND, "找不到节点「" + value + "」");
        }
        NodeStatus status = registry.statusOf(node);
        if (status != NodeStatus.ONLINE) {
            throw new NodeException(NodeException.UNAVAILABLE, "节点不可用，无法保存为默认节点");
        }
        store.save(new PrincipalNodePreference(principal.tenantId(),
                principal.principalId(), node.nodeId(), clock.now()));
        return new PreferenceView(node.nodeId(), null);
    }

    /** 解析新建项目目标节点；显式指定优先，其次偏好（不可用直接报错），最后 server。 */
    public NodeRegistryService.NodeRef resolveForNewProject(String tenantId, String principalId,
                                                            String explicitNode) {
        if (explicitNode != null && !explicitNode.isBlank()) {
            return registry.requireUsable(tenantId, principalId, explicitNode);
        }
        Optional<PrincipalNodePreference> stored = store.find(tenantId, principalId);
        if (stored.isEmpty()
                || NodeRegistryService.SERVER_NODE_ID.equals(stored.get().defaultNodeId())) {
            return registry.requireUsable(tenantId, principalId,
                    NodeRegistryService.SERVER_NODE_ID);
        }
        String preferredId = stored.get().defaultNodeId();
        Node node;
        try {
            node = registry.requireOwnedNode(tenantId, principalId, preferredId);
        } catch (NodeException missing) {
            throw new NodeException(NodeException.DEFAULT_UNAVAILABLE,
                    "默认节点已不可用，请另选节点或更新默认节点。", "nodeId");
        }
        NodeStatus status = registry.statusOf(node);
        if (status != NodeStatus.ONLINE) {
            throw new NodeException(NodeException.DEFAULT_UNAVAILABLE,
                    "默认节点「" + node.nodeName() + "」" + statusReason(status)
                            + "；新建项目时需要另选节点或等它上线。", "nodeId");
        }
        return new NodeRegistryService.NodeRef(node.nodeId(), node.nodeName(), false,
                NodeStatus.ONLINE, node.mossHome());
    }

    private String statusReason(NodeStatus status) {
        return switch (status) {
            case OFFLINE -> "离线";
            case INCOMPATIBLE -> "版本不兼容";
            case REVOKED -> "已撤销";
            default -> "状态未知";
        };
    }
}
