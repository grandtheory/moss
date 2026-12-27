package io.github.grandtheory.moss.application.toolguard;

/** 校验显式资源存在且属于声明的 owner；实现由 harness 组合现有 stores。 */
public interface ToolResourceLookup {

    boolean existsOwnedBy(ResourceRef resource, String tenantId);

    ToolResourceLookup DENY_ALL = (resource, tenantId) -> false;
}
