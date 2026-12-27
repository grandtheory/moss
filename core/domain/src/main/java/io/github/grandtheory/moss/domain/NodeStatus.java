package io.github.grandtheory.moss.domain;

/** 节点对外可见状态；由连接、版本与撤销事实派生，不落库。 */
public enum NodeStatus {
    ONLINE,
    OFFLINE,
    INCOMPATIBLE,
    REVOKED,
    UNKNOWN;

    public String wire() {
        return switch (this) {
            case ONLINE -> "online";
            case OFFLINE -> "offline";
            case INCOMPATIBLE -> "incompatible";
            case REVOKED -> "revoked";
            case UNKNOWN -> "unknown";
        };
    }
}
