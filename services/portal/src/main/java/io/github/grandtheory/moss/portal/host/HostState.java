package io.github.grandtheory.moss.portal.host;

/** 一个 Principal 的 Host 生命周期。 */
public enum HostState {
    NEW,
    STARTING,
    READY,
    FAILED,
    STOPPING
}
