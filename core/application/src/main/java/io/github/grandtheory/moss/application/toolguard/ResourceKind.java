package io.github.grandtheory.moss.application.toolguard;

/** 跨 Principal/外部请求指向的资源类型。 */
public enum ResourceKind {
    SESSION,
    WORKSPACE,
    AGENT,
    TENANT
}
