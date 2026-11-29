package io.github.grandtheory.moss.domain;

/** 租户边界：Principal、Workspace、Agent、Session 都必须属于同一个 Tenant。 */
public record Tenant(String tenantId, String name, TenantStatus status) {

    public Tenant {
        DomainChecks.requireText(tenantId, "tenantId");
        DomainChecks.requireText(name, "name");
        DomainChecks.requirePresent(status, "status");
    }

    public boolean active() {
        return status == TenantStatus.ACTIVE;
    }
}
