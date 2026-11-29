package io.github.grandtheory.moss.application.port;

import java.util.Optional;

import io.github.grandtheory.moss.domain.Tenant;

/** 租户读取与引导创建。 */
public interface TenantStore {

    Optional<Tenant> find(String tenantId);

    /** 不存在时插入；已存在时不覆盖。用于部署/CLI 引导，不承担租户管理。 */
    void ensure(Tenant tenant);
}
