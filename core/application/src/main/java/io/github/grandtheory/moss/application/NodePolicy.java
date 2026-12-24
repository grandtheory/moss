package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.util.Set;

/** 节点协议/版本/心跳/配对/确认方案/命令超时策略；Portal 配置投影。 */
public record NodePolicy(
        Set<String> protocols,
        String minAgentVersion,
        String minDshVersion,
        Duration heartbeatInterval,
        Duration offlineAfter,
        Duration pairingTtl,
        Duration proposalTtl,
        Duration commandTimeout) {

    public static NodePolicy defaults() {
        return new NodePolicy(
                Set.of("moss.node.v1"), "0.1.0", "0.2.3-alpha.2",
                Duration.ofSeconds(10), Duration.ofSeconds(50),
                Duration.ofMinutes(15), Duration.ofMinutes(15),
                Duration.ofSeconds(10));
    }

    public NodePolicy {
        protocols = protocols == null ? Set.of("moss.node.v1") : Set.copyOf(protocols);
        minAgentVersion = minAgentVersion == null || minAgentVersion.isBlank()
                ? "0.1.0" : minAgentVersion;
        minDshVersion = minDshVersion == null || minDshVersion.isBlank()
                ? "0.2.3-alpha.2" : minDshVersion;
        heartbeatInterval = heartbeatInterval == null ? Duration.ofSeconds(10) : heartbeatInterval;
        offlineAfter = offlineAfter == null ? Duration.ofSeconds(50) : offlineAfter;
        pairingTtl = pairingTtl == null ? Duration.ofMinutes(15) : pairingTtl;
        proposalTtl = proposalTtl == null ? Duration.ofMinutes(15) : proposalTtl;
        commandTimeout = commandTimeout == null ? Duration.ofSeconds(10) : commandTimeout;
    }
}
