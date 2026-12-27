package io.github.grandtheory.moss.harness.memory;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.github.grandtheory.moss.application.toolguard.ToolGrant;
import io.github.grandtheory.moss.application.toolguard.ToolPermissionStore;

/** 开发/测试用权限表；生产由 PG 实现。 */
public final class InMemoryToolPermissionStore implements ToolPermissionStore {

    private final Map<String, Set<String>> activeRoles = new HashMap<>();
    private final Map<String, ToolGrant> grants = new HashMap<>();

    @Override
    public synchronized void grantRole(String tenantId, String principalId, String role) {
        activeRoles.computeIfAbsent(key(tenantId, principalId), ignored -> new HashSet<>())
                .add(role);
    }

    public synchronized void revokeRoles(String tenantId, String principalId) {
        activeRoles.remove(key(tenantId, principalId));
    }

    @Override
    public synchronized void grantTool(String tenantId, String principalId, String tool,
                                       io.github.grandtheory.moss.application.toolguard.ToolRisk maxRisk) {
        grants.put(key(tenantId, principalId) + "|" + tool, new ToolGrant(maxRisk));
    }

    public synchronized void revokeTool(String tenantId, String principalId, String tool) {
        grants.remove(key(tenantId, principalId) + "|" + tool);
    }

    @Override
    public synchronized boolean hasActiveRole(String tenantId, String principalId) {
        Set<String> roles = activeRoles.get(key(tenantId, principalId));
        return roles != null && !roles.isEmpty();
    }

    @Override
    public synchronized Optional<ToolGrant> findGrant(
            String tenantId, String principalId, String tool) {
        return Optional.ofNullable(grants.get(key(tenantId, principalId) + "|" + tool));
    }

    private static String key(String tenantId, String principalId) {
        return tenantId + "|" + principalId;
    }
}
