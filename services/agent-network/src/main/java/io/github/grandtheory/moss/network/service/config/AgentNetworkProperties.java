package io.github.grandtheory.moss.network.service.config;

import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "moss.agent-network")
public class AgentNetworkProperties {
    private final Db db = new Db();
    private String gatewayId = "gateway-local";
    private String gatewayEndpoint;
    private long heartbeatIntervalMs = 15_000;
    private long heartbeatTimeoutMs = 45_000;
    private long heartbeatSweepMs = 1_000;
    private long commandTimeoutMs = 30_000;
    private String adminToken;
    private boolean allowAnonymousCallers = false;
    private Map<String, String> callerTokens = new LinkedHashMap<>();

    public Db getDb() {
        return db;
    }

    public String getGatewayId() {
        return gatewayId;
    }

    public void setGatewayId(String gatewayId) {
        this.gatewayId = gatewayId;
    }

    public String getGatewayEndpoint() {
        return gatewayEndpoint;
    }

    public void setGatewayEndpoint(String gatewayEndpoint) {
        this.gatewayEndpoint = gatewayEndpoint;
    }

    public long getHeartbeatIntervalMs() {
        return heartbeatIntervalMs;
    }

    public void setHeartbeatIntervalMs(long heartbeatIntervalMs) {
        this.heartbeatIntervalMs = heartbeatIntervalMs;
    }

    public long getHeartbeatTimeoutMs() {
        return heartbeatTimeoutMs;
    }

    public void setHeartbeatTimeoutMs(long heartbeatTimeoutMs) {
        this.heartbeatTimeoutMs = heartbeatTimeoutMs;
    }

    public long getHeartbeatSweepMs() {
        return heartbeatSweepMs;
    }

    public void setHeartbeatSweepMs(long heartbeatSweepMs) {
        this.heartbeatSweepMs = heartbeatSweepMs;
    }

    public long getCommandTimeoutMs() {
        return commandTimeoutMs;
    }

    public void setCommandTimeoutMs(long commandTimeoutMs) {
        this.commandTimeoutMs = commandTimeoutMs;
    }

    public String getAdminToken() {
        return adminToken;
    }

    public void setAdminToken(String adminToken) {
        this.adminToken = adminToken;
    }

    public boolean isAllowAnonymousCallers() {
        return allowAnonymousCallers;
    }

    public void setAllowAnonymousCallers(boolean allowAnonymousCallers) {
        this.allowAnonymousCallers = allowAnonymousCallers;
    }

    public Map<String, String> getCallerTokens() {
        return callerTokens;
    }

    public void setCallerTokens(Map<String, String> callerTokens) {
        this.callerTokens = callerTokens == null ? new LinkedHashMap<>() : new LinkedHashMap<>(callerTokens);
    }

    public static class Db {
        private String url;
        private String username;
        private String password;

        public String getUrl() {
            return url;
        }

        public void setUrl(String url) {
            this.url = url;
        }

        public String getUsername() {
            return username;
        }

        public void setUsername(String username) {
            this.username = username;
        }

        public String getPassword() {
            return password;
        }

        public void setPassword(String password) {
            this.password = password;
        }
    }
}
