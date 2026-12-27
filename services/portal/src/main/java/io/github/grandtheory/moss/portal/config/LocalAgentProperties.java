package io.github.grandtheory.moss.portal.config;

import java.net.URI;
import java.time.Duration;
import java.util.Locale;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * {@code moss.portal.local-agent.*} 配置。
 *
 * <p>未配置时默认关闭；启用但地址/token/时间不合法时 fail-closed（仅禁用本地 Agent，
 * 不影响 Portal 既有功能）。任何日志、异常、审计或响应都不得输出 token。
 */
@ConfigurationProperties(prefix = "moss.portal.local-agent")
public record LocalAgentProperties(
        @DefaultValue("false") boolean enabled,
        @DefaultValue Lattice lattice,
        @DefaultValue("5s") Duration connectTimeout,
        @DefaultValue("10s") Duration requestTimeout,
        @DefaultValue("15m") Duration nodeIdle,
        @DefaultValue("1m") Duration nodeReapInterval,
        @DefaultValue Stream stream) {

    public LocalAgentProperties {
        lattice = lattice == null ? new Lattice(null, null, null, null) : lattice;
        stream = stream == null ? new Stream(null, null, null) : stream;
        connectTimeout = connectTimeout == null ? Duration.ofSeconds(5) : connectTimeout;
        requestTimeout = requestTimeout == null ? Duration.ofSeconds(10) : requestTimeout;
        nodeIdle = nodeIdle == null ? Duration.ofMinutes(15) : nodeIdle;
        nodeReapInterval = nodeReapInterval == null ? Duration.ofMinutes(1) : nodeReapInterval;
    }

    public record Lattice(
            String httpUrl,
            String gatewayUrl,
            String callerToken,
            String adminToken) {

        public Lattice {
            httpUrl = normalize(httpUrl);
            gatewayUrl = normalize(gatewayUrl);
            callerToken = normalizeSecret(callerToken);
            adminToken = normalizeSecret(adminToken);
        }

        @Override
        public String toString() {
            return "Lattice[httpUrl=" + httpUrl + ", gatewayUrl=" + gatewayUrl
                    + ", callerToken=***, adminToken=***]";
        }

        private static String normalize(String value) {
            return value == null || value.isBlank() ? null : value.trim();
        }

        private static String normalizeSecret(String value) {
            return value == null || value.isBlank() ? null : value;
        }
    }

    public record Stream(
            @DefaultValue("15s") Duration revalidateInterval,
            @DefaultValue("15s") Duration heartbeatInterval,
            @DefaultValue("30m") Duration timeout) {

        public Stream {
            revalidateInterval = revalidateInterval == null
                    ? Duration.ofSeconds(15) : revalidateInterval;
            heartbeatInterval = heartbeatInterval == null
                    ? Duration.ofSeconds(15) : heartbeatInterval;
            timeout = timeout == null ? Duration.ofMinutes(30) : timeout;
        }
    }

    /** null 表示可用；否则是安全的禁用原因（不含任何值）。 */
    public String disabledReason() {
        if (!enabled) {
            return "disabled";
        }
        if (lattice.callerToken() == null) {
            return "missing caller token";
        }
        if (lattice.adminToken() == null) {
            return "missing admin token";
        }
        String httpProblem = validateHttpUrl(lattice.httpUrl());
        if (httpProblem != null) {
            return httpProblem;
        }
        String wsProblem = validateGatewayUrl(lattice.gatewayUrl());
        if (wsProblem != null) {
            return wsProblem;
        }
        if (!positive(connectTimeout) || !positive(requestTimeout)
                || !positive(nodeIdle) || !positive(nodeReapInterval)) {
            return "non-positive timeout";
        }
        if (!positive(stream.revalidateInterval()) || !positive(stream.heartbeatInterval())
                || !positive(stream.timeout())) {
            return "non-positive stream timeout";
        }
        return null;
    }

    public boolean usable() {
        return enabled && disabledReason() == null;
    }

    private static boolean positive(Duration value) {
        return value != null && !value.isZero() && !value.isNegative();
    }

    private static String validateHttpUrl(String value) {
        if (value == null) {
            return "missing http url";
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            return "invalid http url";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"http".equals(scheme) && !"https".equals(scheme)) {
            return "invalid http url scheme";
        }
        if (uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            return "invalid http url";
        }
        String path = uri.getRawPath();
        if (path != null && !path.isEmpty() && !"/".equals(path)) {
            return "invalid http url path";
        }
        if ("http".equals(scheme) && !isLoopback(uri.getHost())) {
            return "non-loopback http url must use https";
        }
        return null;
    }

    private static String validateGatewayUrl(String value) {
        if (value == null) {
            return "missing gateway url";
        }
        URI uri;
        try {
            uri = URI.create(value);
        } catch (IllegalArgumentException invalid) {
            return "invalid gateway url";
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!"ws".equals(scheme) && !"wss".equals(scheme)) {
            return "invalid gateway url scheme";
        }
        if (uri.getHost() == null || uri.getHost().isBlank()
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null) {
            return "invalid gateway url";
        }
        if ("ws".equals(scheme) && !isLoopback(uri.getHost())) {
            return "non-loopback gateway url must use wss";
        }
        return null;
    }

    private static boolean isLoopback(String host) {
        String normalized = host.toLowerCase(Locale.ROOT);
        if (normalized.startsWith("[") && normalized.endsWith("]")) {
            normalized = normalized.substring(1, normalized.length() - 1);
        }
        if ("localhost".equals(normalized) || "::1".equals(normalized)) {
            return true;
        }
        String[] parts = normalized.split("\\.", -1);
        if (parts.length != 4 || !"127".equals(parts[0])) {
            return false;
        }
        for (String part : parts) {
            if (part.isEmpty() || part.length() > 3) {
                return false;
            }
            for (int i = 0; i < part.length(); i++) {
                char ch = part.charAt(i);
                if (ch < '0' || ch > '9') {
                    return false;
                }
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    @Override
    public String toString() {
        return "LocalAgentProperties[enabled=" + enabled + ", lattice=" + lattice
                + ", connectTimeout=" + connectTimeout + ", requestTimeout=" + requestTimeout
                + ", nodeIdle=" + nodeIdle + ", nodeReapInterval=" + nodeReapInterval
                + ", stream=" + stream + ", usable=" + usable() + "]";
    }
}
