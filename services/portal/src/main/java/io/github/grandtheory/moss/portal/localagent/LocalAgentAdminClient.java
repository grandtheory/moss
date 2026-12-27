package io.github.grandtheory.moss.portal.localagent;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import cn.grandtheory.lattice.sdk.model.AgentProfile;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Lattice admin HTTP 的最小封装：只做 Main Agent 实例确保与凭据轮换。
 *
 * <p>admin token 只放在请求头，不写日志/异常/响应；解析响应失败时不打印响应体
 *（轮换响应包含节点 token）。
 */
public final class LocalAgentAdminClient {

    private static final Logger log = LoggerFactory.getLogger(LocalAgentAdminClient.class);
    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private final LocalAgentProperties properties;
    private final HttpClient http;
    private final URI baseUri;
    private final Duration requestTimeout;

    public LocalAgentAdminClient(LocalAgentProperties properties) {
        this.properties = properties;
        boolean usable = properties.usable();
        this.http = usable
                ? HttpClient.newBuilder()
                    .connectTimeout(properties.connectTimeout())
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .version(HttpClient.Version.HTTP_1_1)
                    .build()
                : null;
        this.baseUri = usable
                ? URI.create(trimSlash(properties.lattice().httpUrl()))
                : null;
        this.requestTimeout = usable
                ? properties.requestTimeout() : Duration.ofSeconds(10);
    }

    /**
     * 注册 {@code main@<principalId>} 实例（listed=false）。
     *
     * @return true 表示本次创建成功；false 表示已存在（HTTP 409），由调用方核对类型/状态
     */
    public boolean registerMainAgent(String agentId, AgentProfile profile) {
        requireUsable();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("agentId", agentId);
        body.put("agentType", profile.agentType());
        body.put("runtimeRef", profile.runtimeRef());
        body.put("displayName", profile.displayName());
        body.put("description", profile.description());
        body.put("instructions", profile.instructions());
        body.put("protocolVersion", profile.protocolVersion());
        body.put("catalogVersion", profile.catalogVersion());
        body.put("listed", false);
        HttpResponse<String> response = send("POST", "/api/v1/admin/instances", body);
        if (response.statusCode() >= 200 && response.statusCode() < 300) {
            verifyRegistered(response, agentId, profile);
            return true;
        }
        if (response.statusCode() == 409) {
            return false;
        }
        throw adminFailure("register", response);
    }

    /** 轮换并返回新的节点实例凭据（只存在调用方内存）。 */
    public String rotateCredential(String agentId) {
        requireUsable();
        HttpResponse<String> response = send("POST",
                "/api/v1/admin/instances/" + encodeSegment(agentId) + "/credentials/rotate",
                Map.of());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw adminFailure("rotate", response);
        }
        try {
            JsonNode root = JSON.readTree(response.body() == null ? "" : response.body());
            JsonNode token = root.path("token");
            if (!token.isString() || token.asText().isBlank()) {
                throw LocalAgentException.unavailable("Lattice admin 响应缺少节点凭据");
            }
            return token.asText();
        } catch (LocalAgentException failure) {
            throw failure;
        } catch (RuntimeException invalid) {
            // 不输出响应体：其中可能含节点凭据。
            throw LocalAgentException.unavailable("Lattice admin 响应无法解析");
        }
    }

    private HttpResponse<String> send(String method, String path, Map<String, Object> body) {
        String payload;
        try {
            payload = JSON.writeValueAsString(body);
        } catch (RuntimeException failure) {
            throw LocalAgentException.unavailable("Lattice admin 请求序列化失败");
        }
        HttpRequest request = HttpRequest.newBuilder(baseUri.resolve(path))
                .timeout(requestTimeout)
                .header("Accept", "application/json")
                .header("Content-Type", "application/json")
                .header("X-Admin-Token", properties.lattice().adminToken())
                .method(method, HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                .build();
        try {
            return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw LocalAgentException.unavailable("Lattice admin 请求被中断");
        } catch (IOException failure) {
            log.warn("lattice admin {} unavailable: {}", method, failure.getClass().getSimpleName());
            throw LocalAgentException.unavailable("Lattice admin 暂不可用");
        }
    }

    private void verifyRegistered(HttpResponse<String> response, String agentId,
                                  AgentProfile profile) {
        try {
            JsonNode root = JSON.readTree(response.body() == null ? "" : response.body());
            String returnedId = root.path("agentId").isString() ? root.path("agentId").asText() : null;
            String returnedType = root.path("agentType").isString()
                    ? root.path("agentType").asText() : null;
            JsonNode revoked = root.path("revokedAt");
            boolean revokedActive = revoked.isString() && !revoked.asText().isBlank();
            if (!agentId.equals(returnedId)
                    || !profile.agentType().equals(returnedType)
                    || revokedActive) {
                throw LocalAgentException.unavailable("Lattice admin 返回的实例信息不符合预期");
            }
        } catch (LocalAgentException failure) {
            throw failure;
        } catch (RuntimeException invalid) {
            // 不输出响应体：其中可能含实例元数据。
            throw LocalAgentException.unavailable("Lattice admin 响应无法解析");
        }
    }

    private LocalAgentException adminFailure(String action, HttpResponse<String> response) {
        int status = response.statusCode();
        log.warn("lattice admin {} failed status={}", action, status);
        return LocalAgentException.unavailable(
                "Lattice admin " + action + " 失败 (HTTP " + status + ")");
    }

    private void requireUsable() {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
    }

    private static String encodeSegment(String value) {
        return java.net.URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    private static String trimSlash(String value) {
        String result = value;
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
