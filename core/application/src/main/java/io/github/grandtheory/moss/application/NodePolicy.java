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
        String protocolsValue = setting("moss.node.protocols", "MOSS_NODE_PROTOCOLS");
        Set<String> protocols = protocolsValue == null || protocolsValue.isBlank()
                ? Set.of("moss.node.v1")
                : Set.of(protocolsValue.split("\\s*,\\s*"));
        return new NodePolicy(
                protocols,
                valueOr(setting("moss.node.min-agent-version", "MOSS_NODE_MIN_AGENT_VERSION"), "0.1.0"),
                valueOr(setting("moss.node.min-dsh-version", "MOSS_NODE_MIN_DSH_VERSION"), "0.2.3-alpha.2"),
                durationOr(setting("moss.node.heartbeat-seconds", "MOSS_NODE_HEARTBEAT_SECONDS"), 10),
                durationOr(setting("moss.node.offline-seconds", "MOSS_NODE_OFFLINE_SECONDS"), 50),
                durationOr(setting("moss.node.pairing-ttl-seconds", "MOSS_NODE_PAIRING_TTL_SECONDS"), 900),
                durationOr(setting("moss.node.proposal-ttl-seconds", "MOSS_NODE_PROPOSAL_TTL_SECONDS"), 900),
                durationOr(setting("moss.node.command-timeout-seconds", "MOSS_NODE_COMMAND_TIMEOUT_SECONDS"), 10));
    }

    private static String setting(String property, String environment) {
        String value = System.getProperty(property);
        if (value == null || value.isBlank()) {
            value = System.getenv(environment);
        }
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static String valueOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Duration durationOr(String raw, long fallbackSeconds) {
        if (raw == null) {
            return Duration.ofSeconds(fallbackSeconds);
        }
        String normalized = raw.trim().toLowerCase();
        try {
            if (normalized.endsWith("ms")) {
                return Duration.ofMillis(Long.parseLong(normalized.substring(0, normalized.length() - 2)));
            }
            if (normalized.endsWith("s")) {
                return Duration.ofSeconds(Long.parseLong(normalized.substring(0, normalized.length() - 1)));
            }
            if (normalized.endsWith("m")) {
                return Duration.ofMinutes(Long.parseLong(normalized.substring(0, normalized.length() - 1)));
            }
            return Duration.ofSeconds(Long.parseLong(normalized));
        } catch (RuntimeException invalid) {
            return Duration.ofSeconds(fallbackSeconds);
        }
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
