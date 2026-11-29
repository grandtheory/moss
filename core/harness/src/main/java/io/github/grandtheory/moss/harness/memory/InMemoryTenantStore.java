package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.TenantStore;
import io.github.grandtheory.moss.domain.Tenant;

/** 契约测试用的内存租户表。 */
public final class InMemoryTenantStore implements TenantStore {

    private final Map<String, Tenant> tenants = new ConcurrentHashMap<>();

    public InMemoryTenantStore(Tenant... initial) {
        for (Tenant tenant : initial) {
            tenants.put(tenant.tenantId(), tenant);
        }
    }

    public void put(Tenant tenant) {
        tenants.put(tenant.tenantId(), tenant);
    }

    @Override
    public Optional<Tenant> find(String tenantId) {
        return Optional.ofNullable(tenants.get(tenantId));
    }

    @Override
    public void ensure(Tenant tenant) {
        tenants.putIfAbsent(tenant.tenantId(), tenant);
    }
}
