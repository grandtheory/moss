package io.github.grandtheory.moss.application.toolguard;

import java.util.Optional;

/** 平台配置的 Principal 角色与工具授权。 */
public interface ToolPermissionStore {

    boolean hasActiveRole(String tenantId, String principalId);

    Optional<ToolGrant> findGrant(String tenantId, String principalId, String tool);

    /** 运维/本地 UAT 的显式授权；生产权限管理走独立单元。 */
    default void grantRole(String tenantId, String principalId, String role) {
        throw new UnsupportedOperationException("该 store 不支持写入角色");
    }

    /** 运维/本地 UAT 的显式授权；生产权限管理走独立单元。 */
    default void grantTool(String tenantId, String principalId, String tool, ToolRisk maxRisk) {
        throw new UnsupportedOperationException("该 store 不支持写入工具授权");
    }
}
