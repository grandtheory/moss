package io.github.grandtheory.moss.portal.localagent;

/** 浏览器可见的本地 Agent 状态（界面映射：已连接 / 离线 / 不可用）。 */
public enum LocalAgentStatus {
    CONNECTED,
    OFFLINE,
    UNAVAILABLE;

    public String wire() {
        return name();
    }
}
