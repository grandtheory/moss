package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 一个本地节点只绑定一个 Principal × Workspace；node_id 主键保证唯一。 */
public record NodeBinding(
        String nodeId,
        String tenantId,
        String principalId,
        String workspaceId,
        Instant boundAt) {

    public NodeBinding {
        DomainChecks.requireId(nodeId, "nodeId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requirePresent(boundAt, "boundAt");
    }
}
