package io.github.grandtheory.moss.application.port;

import java.nio.file.Path;
import java.util.Optional;

/**
 * 会话 → Runtime 的绝对路径。
 *
 * <p>工厂只拿到 sessionId，不能自己决定 cwd；启动参数由应用层按归属链解析，
 * 适配器只接收已经校验过的绝对路径。
 */
public interface RuntimeLocationLookup {

    Optional<RuntimeLocation> locate(String sessionId);

    /** 一个 Principal 的 Runtime 目录；全部为绝对路径。 */
    record RuntimeLocation(
            String tenantId,
            String principalId,
            String workspaceId,
            int osUid,
            Path principalRoot,
            Path workspaceRoot,
            Path sessionsRoot,
            Path tmpRoot,
            Path homeRoot,
            Path dshHome,
            Path patchFile) {

        public RuntimeLocation {
            requireText(tenantId, "tenantId");
            requireText(principalId, "principalId");
            requireText(workspaceId, "workspaceId");
            if (osUid <= 0) {
                throw new IllegalArgumentException("osUid 必须大于 0");
            }
            requireAbsolute(principalRoot, "principalRoot");
            requireAbsolute(workspaceRoot, "workspaceRoot");
            requireAbsolute(sessionsRoot, "sessionsRoot");
            requireAbsolute(tmpRoot, "tmpRoot");
            requireAbsolute(homeRoot, "homeRoot");
            requireAbsolute(dshHome, "dshHome");
            requireAbsolute(patchFile, "patchFile");
            if (!workspaceRoot.getParent().equals(principalRoot)
                    || !sessionsRoot.getParent().equals(principalRoot)
                    || !tmpRoot.getParent().equals(principalRoot)
                    || !homeRoot.getParent().equals(principalRoot)
                    || !dshHome.getParent().equals(principalRoot)) {
                throw new IllegalArgumentException("Runtime 目录必须位于 Principal 根下: " + principalRoot);
            }
        }

        private static void requireText(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(field + " 不能为空");
            }
        }

        private static void requireAbsolute(Path value, String field) {
            if (value == null || !value.isAbsolute()) {
                throw new IllegalArgumentException(field + " 必须是绝对路径");
            }
        }
    }
}
