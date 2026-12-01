package io.github.grandtheory.moss.application.toolguard;

import java.util.Optional;

/** 平台配置的 Principal 角色与工具授权。 */
public interface ToolPermissionStore {

    boolean hasActiveRole(String tenantId, String principalId);

    Optional<ToolGrant> findGrant(String tenantId, String principalId, String tool);
}
