package io.github.grandtheory.moss.application.toolguard;

/** 显式资源引用；跨 Principal 必须走这里，不靠解析任意路径。 */
public record ResourceRef(
        String ownerPrincipalId,
        ResourceKind kind,
        String resourceId) {

    public ResourceRef {
        if (kind == null) {
            throw new IllegalArgumentException("kind 不能为空");
        }
        if (resourceId == null || resourceId.isBlank()) {
            throw new IllegalArgumentException("resourceId 不能为空");
        }
        if (kind != ResourceKind.TENANT
                && (ownerPrincipalId == null || ownerPrincipalId.isBlank())) {
            throw new IllegalArgumentException("ownerPrincipalId 不能为空");
        }
    }
}
