package io.github.grandtheory.moss.portal.host;

/** 给页面/轮询看的稳定状态；reason 已脱敏。 */
public record HostStatus(HostState state, String reason) {

    public static HostStatus of(HostState state) {
        return new HostStatus(state, null);
    }
}
