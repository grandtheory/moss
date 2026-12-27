package io.github.grandtheory.moss.network.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentNetworkAnonymousDisabledIntegrationTest {
    private static final String ADMIN_TOKEN = "test-admin";
    private static final String GATEWAY_ID = "anon-disabled-gateway";

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("moss.agent-network.db.url", AgentNetworkIntegrationTest.POSTGRES::getJdbcUrl);
        registry.add("moss.agent-network.db.username", AgentNetworkIntegrationTest.POSTGRES::getUsername);
        registry.add("moss.agent-network.db.password", AgentNetworkIntegrationTest.POSTGRES::getPassword);
        registry.add("moss.agent-network.admin-token", () -> ADMIN_TOKEN);
        registry.add("moss.agent-network.caller-tokens[token-a]", () -> "caller-a");
        registry.add("moss.agent-network.allow-anonymous-callers", () -> "false");
        registry.add("moss.agent-network.gateway-id", () -> GATEWAY_ID);
    }

    @LocalServerPort
    int port;

    private final HttpClient http = HttpClient.newHttpClient();

    @Test
    void discoveryEndpointsRequireCallerTokenWhenAnonymousDisabled() throws Exception {
        for (String path : List.of(
                "/api/v1/agents",
                "/api/v1/topology",
                "/api/v1/agents/not-registered",
                "/api/v1/agents/not-registered/help")) {
            HttpResponse<String> response = get(path, Map.of());
            assertThat(response.statusCode()).as(path).isEqualTo(401);
            assertThat(response.body()).contains("E_UNAUTHORIZED");
        }
        HttpResponse<String> invalid = get("/api/v1/agents",
                Map.of("Authorization", "Bearer invalid-token"));
        assertThat(invalid.statusCode()).isEqualTo(401);
        HttpResponse<String> authorized = get("/api/v1/agents",
                Map.of("Authorization", "Bearer token-a"));
        assertThat(authorized.statusCode()).isEqualTo(200);
    }

    private HttpResponse<String> get(String path, Map<String, String> headers) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + path)).GET();
        headers.forEach(builder::header);
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }
}
