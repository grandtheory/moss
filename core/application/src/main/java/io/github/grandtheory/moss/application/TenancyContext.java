package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.Workspace;

/** 一次请求解析出来的完整归属链；后续每一步都以它为准。 */
public record TenancyContext(
        Tenant tenant,
        Principal principal,
        Workspace workspace,
        Agent agent,
        Session session) {

    public TenancyContext {
        if (tenant == null || principal == null || workspace == null || agent == null || session == null) {
            throw new IllegalArgumentException("TenancyContext 不接受 null 字段");
        }
    }
}
