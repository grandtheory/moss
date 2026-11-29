package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.Tenant;

/** 租户读取。 */
public interface TenantStore {

    Optional<Tenant> find(String tenantId);
}
