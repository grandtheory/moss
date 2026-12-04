package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/**
 * 启动一个 Principal 的 Runtime 时解析出的归属链，不包含 Session。
 *
 * <p>宿主要在浏览器打开前 provision Workspace、把固定身份交给 Host；
 * Session 由 DSH 创建后由 {@code moss-runtime-plugin} 采纳，不在这里预建。
 */
public record PrincipalContext(
        Tenant tenant,
        Principal principal,
        Workspace workspace,
        Agent agent) {

    public PrincipalContext {
        if (tenant == null || principal == null || workspace == null || agent == null) {
            throw new IllegalArgumentException("PrincipalContext 不接受 null 字段");
        }
    }
}
