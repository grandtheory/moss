package io.github.grandtheory.moss.domain;

/** 租户状态；停用后该租户下所有入口都必须拒绝。 */
public enum TenantStatus {
    ACTIVE,
    SUSPENDED
}
