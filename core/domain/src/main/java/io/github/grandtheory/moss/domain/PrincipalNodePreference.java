package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** Principal 级新建项目默认节点；defaultNodeId 为 server 或本地节点 id。 */
public record PrincipalNodePreference(
        String tenantId,
        String principalId,
        String defaultNodeId,
        Instant updatedAt) {

    public PrincipalNodePreference {
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(defaultNodeId, "defaultNodeId");
        DomainChecks.requirePresent(updatedAt, "updatedAt");
    }
}
