package io.github.grandtheory.moss.portal.localagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.method.annotation.AuthenticationPrincipalArgumentResolver;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import cn.grandtheory.lattice.sdk.model.AgentEvent;
import cn.grandtheory.lattice.sdk.model.RelationStatus;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.portal.security.MossOidcUser;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

class LocalAgentSseTest {

    private static final ObjectMapper JSON = JsonMapper.builder().build();

    private LocalAgentTestSupport.FakeCaller caller;
    private LocalAgentTestSupport.Runtime runtime;
    private MockMvc mockMvc;

    @BeforeEach
    void setUp() throws Exception {
        caller = new LocalAgentTestSupport.FakeCaller();
        caller.descriptors.put("local-agent-alice",
                LocalAgentTestSupport.projectAgent("local-agent-alice", "家里的开发机", "ONLINE"));
        caller.descriptors.put("local-agent-bob",
                LocalAgentTestSupport.projectAgent("local-agent-bob", "bob 的开发机", "ONLINE"));
        caller.relations.put("main@p_alice", List.of(
                LocalAgentTestSupport.relation("rel-a", "local-agent-alice", "main@p_alice",
                        RelationStatus.ACTIVE)));
        caller.relations.put("main@p_bob", List.of(
                LocalAgentTestSupport.relation("rel-b", "local-agent-bob", "main@p_bob",
                        RelationStatus.ACTIVE)));
        runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1",
                        Duration.ofSeconds(2), Duration.ofSeconds(2),
                        Duration.ofMinutes(15), Duration.ofSeconds(30),
                        Duration.ofMillis(100), Duration.ofMillis(200), Duration.ofSeconds(5)),
                caller);
        LocalAgentApiController controller = new LocalAgentApiController(runtime.service, runtime.sse, LocalAgentTestSupport.portalProperties());
        mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .setControllerAdvice(new LocalAgentExceptionHandler())
                .setCustomArgumentResolvers(new AuthenticationPrincipalArgumentResolver())
                .build();
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
        if (runtime != null) {
            runtime.close();
        }
    }

    private MossOidcUser login(String principalId) {
        MossOidcUser user = LocalAgentTestSupport.user(principalId);
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, "n/a", List.of()));
        return user;
    }

    @Test
    void validSubscribeForwardsNormalizedEventsInOrderAndResumesFromMaxCursor() throws Exception {
        login("p_alice");
        MvcResult result = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .param("sinceSeq", "1")
                        .header("Last-Event-ID", "2")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andExpect(status().isOk())
                .andReturn();

        awaitCondition(() -> caller.streamCalls.size() == 1, 2000);
        assertThat(caller.streamCalls).hasSize(1);
        assertThat(caller.lastStream().agentId).isEqualTo("local-agent-alice");
        assertThat(caller.lastStream().streamId).isEqualTo("session:s_1");
        assertThat(caller.lastStream().sinceSeq).isEqualTo(2);
        assertThat(LocalAgentTestSupport.texts(runtime.auditCollector.events,
                PortalEventType.LOCAL_AGENT_STREAM_SUBSCRIBED))
                .containsExactly("agent=local-agent-alice;stream=session:s_1");

        caller.lastStream().emit(LocalAgentTestSupport.event("session:s_1", 3, "turn.ended",
                Map.of("status", "FINISHED", "finalText", "已整理 5 条笔记。",
                        "finalTextTruncated", false, "secret", "drop-me")));
        caller.lastStream().emit(LocalAgentTestSupport.event("session:s_1", 4, "message.appended",
                Map.of("text", "你好", "requestId", "drop-request")));
        caller.lastStream().emit(LocalAgentTestSupport.event("session:s_1", 5, "unknown.type",
                Map.of("token", "secret-token")));
        awaitContains(result, "\"sequence\":3", 3000);
        awaitContains(result, "\"sequence\":5", 3000);
        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .contains(":connected")
                .contains("id:3")
                .contains("id:4")
                .contains("id:5")
                .contains("\"type\":\"turn.ended\"")
                .contains("\"finalText\":\"已整理 5 条笔记。\"")
                .doesNotContain("drop-me")
                .doesNotContain("drop-request")
                .doesNotContain("secret-token");
        assertThat(body.indexOf("id:3")).isLessThan(body.indexOf("id:4"));
        assertThat(body.indexOf("id:4")).isLessThan(body.indexOf("id:5"));
        assertThat(body).contains("\"type\":\"unknown.type\"").contains("\"payload\":{}");
    }

    @Test
    void crossPrincipalAndNoEdgeAreRejectedBeforeOpeningUpstream() throws Exception {
        login("p_bob");
        MvcResult cross = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden())
                .andReturn();
        JsonNode crossBody = JSON.readTree(cross.getResponse().getContentAsString());
        assertThat(crossBody.path("error").path("code").asText())
                .isEqualTo("E_LOCAL_AGENT_FORBIDDEN");
        assertThat(caller.streamOpenCount.get()).isZero();

        login("p_alice");
        mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-bob/streams/session:s_1/events")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isForbidden());
        assertThat(caller.streamOpenCount.get()).isZero();
        assertThat(LocalAgentTestSupport.texts(runtime.auditCollector.events,
                PortalEventType.LOCAL_AGENT_DENIED))
                .anyMatch(text -> text.contains("reason=NO_EDGE"));
    }

    @Test
    void invalidStreamAndOfflineTargetReturnJsonErrors() throws Exception {
        login("p_alice");
        MvcResult invalid = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/not-a-session/events")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(JSON.readTree(invalid.getResponse().getContentAsString())
                .path("error").path("code").asText())
                .isEqualTo("E_LOCAL_AGENT_VALIDATION");
        assertThat(caller.streamOpenCount.get()).isZero();

        caller.descriptors.put("local-agent-alice",
                LocalAgentTestSupport.projectAgent("local-agent-alice", "家里的开发机", "OFFLINE"));
        MvcResult offline = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.APPLICATION_JSON))
                .andExpect(status().isServiceUnavailable())
                .andReturn();
        JsonNode node = JSON.readTree(offline.getResponse().getContentAsString());
        assertThat(node.path("error").path("code").asText())
                .isEqualTo("E_LOCAL_AGENT_OFFLINE");
        assertThat(node.path("agent").path("agentName").asText()).isEqualTo("家里的开发机");
        assertThat(caller.streamOpenCount.get()).isZero();
    }

    @Test
    void lifecycleRevalidationClosesUpstreamOnRevokedEdgeAndAudits() throws Exception {
        login("p_alice");
        MvcResult result = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        awaitCondition(() -> caller.streamCalls.size() == 1, 2000);
        caller.relations.put("main@p_alice", List.of());
        awaitContains(result, "portal-error", 3000);
        awaitCondition(() -> caller.lastStream().stream.closed, 2000);
        String body = result.getResponse().getContentAsString();
        assertThat(body)
                .contains("E_LOCAL_AGENT_FORBIDDEN")
                .contains("\"retryable\":false");
        assertThat(LocalAgentTestSupport.texts(runtime.auditCollector.events,
                PortalEventType.LOCAL_AGENT_DENIED))
                .anyMatch(text -> text.contains("reason=EDGE_REVOKED"));
    }

    @Test
    void upstreamEndSendsRetryablePortalErrorAndClientDisconnectClosesUpstream()
            throws Exception {
        login("p_alice");
        MvcResult result = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        awaitCondition(() -> caller.streamCalls.size() == 1, 2000);
        caller.lastStream().stream.finish("E_UNAVAILABLE");
        awaitContains(result, "E_LOCAL_AGENT_UNAVAILABLE", 3000);

        caller.relations.put("main@p_alice", List.of(
                LocalAgentTestSupport.relation("rel-a", "local-agent-alice", "main@p_alice",
                        RelationStatus.ACTIVE)));
        // 新连接在客户端 complete 后关闭上游。
        runtime.nodeFactory.handler = null;
        SecurityContextHolder.getContext().setAuthentication(null);
        login("p_alice");
        MvcResult second = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        awaitCondition(() -> caller.streamCalls.size() == 2, 2000);
        second.getRequest().getAsyncContext().complete();
        awaitCondition(() -> caller.lastStream().stream.closed, 3000);
    }

    @Test
    void upstreamErrorCodeIsMappedIntoPortalError() throws Exception {
        login("p_alice");
        MvcResult result = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        awaitCondition(() -> caller.streamCalls.size() == 1, 2000);
        caller.lastStream().stream.finish("E_FORBIDDEN");
        awaitContains(result, "E_LOCAL_AGENT_FORBIDDEN", 3000);
        // 终态上游错误按映射后的 LocalAgentErrorCode 决定 retryable，不再固定为 true。
        assertThat(result.getResponse().getContentAsString()).contains("\"retryable\":false");
    }

    @Test
    void upstreamErrorMappingCoversNotFoundValidationAndDefault() {
        assertThat(LocalAgentSseService.mapUpstreamError("E_HTTP_404"))
                .isEqualTo(LocalAgentErrorCode.NOT_FOUND);
        assertThat(LocalAgentSseService.mapUpstreamError("E_UNAUTHORIZED"))
                .isEqualTo(LocalAgentErrorCode.FORBIDDEN);
        assertThat(LocalAgentSseService.mapUpstreamError("E_VALIDATION"))
                .isEqualTo(LocalAgentErrorCode.VALIDATION);
        assertThat(LocalAgentSseService.mapUpstreamError("E_UNAVAILABLE"))
                .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
        assertThat(LocalAgentSseService.mapUpstreamError(""))
                .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
        assertThat(LocalAgentSseService.mapUpstreamError(null))
                .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
    }

    @Test
    void lifecycleRevalidationClosesUpstreamWhenTargetGoesOffline() throws Exception {
        login("p_alice");
        MvcResult result = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        awaitCondition(() -> caller.streamCalls.size() == 1, 2000);
        caller.descriptors.put("local-agent-alice",
                LocalAgentTestSupport.projectAgent("local-agent-alice", "家里的开发机", "OFFLINE"));
        awaitContains(result, "E_LOCAL_AGENT_OFFLINE", 3000);
        awaitCondition(() -> caller.lastStream().stream.closed, 2000);
    }

    @Test
    void lifecycleRevalidationClosesUpstreamWhenLatticeUnavailable() throws Exception {
        login("p_alice");
        MvcResult result = mockMvc.perform(get(
                        "/portal/local-agents/api/agents/local-agent-alice/streams/session:s_1/events")
                        .accept(MediaType.TEXT_EVENT_STREAM))
                .andExpect(request().asyncStarted())
                .andReturn();
        awaitCondition(() -> caller.streamCalls.size() == 1, 2000);
        caller.relationsFailure = LocalAgentException.unavailable("Lattice down");
        awaitContains(result, "E_LOCAL_AGENT_UNAVAILABLE", 3000);
        awaitCondition(() -> caller.lastStream().stream.closed, 2000);
        assertThat(result.getResponse().getContentAsString()).contains("\"retryable\":true");
    }

    @Test
    void normalizerOnlyKeepsWhitelistedFields() {
        LocalAgentEventNormalizer normalizer = new LocalAgentEventNormalizer();
        AgentEvent event = LocalAgentTestSupport.event("session:s_1", 9, "tool.result",
                Map.of("toolName", "bash", "status", "COMPLETED", "preview", "secret"));
        LocalAgentEventNormalizer.NormalizedEvent normalized = normalizer.normalize(event);
        assertThat(normalized.payload()).containsOnlyKeys("toolName", "status");
        AgentEvent todoEvent = LocalAgentTestSupport.event("session:s_1", 10, "todo.created",
                Map.of("todo", Map.of("title", "确认发布范围", "payload", Map.of("x", 1))));
        assertThat(normalizer.normalize(todoEvent).payload())
                .containsEntry("title", "确认发布范围")
                .hasSize(1);
        AgentEvent relativeArtifact = LocalAgentTestSupport.event("session:s_1", 11,
                "artifact.created", Map.of("path", "notes/report.md"));
        assertThat(normalizer.normalize(relativeArtifact).payload())
                .containsEntry("path", "notes/report.md");
        AgentEvent absoluteArtifact = LocalAgentTestSupport.event("session:s_1", 12,
                "artifact.created", Map.of("path", "/etc/passwd"));
        assertThat(normalizer.normalize(absoluteArtifact).payload()).isEmpty();
        AgentEvent traversalArtifact = LocalAgentTestSupport.event("session:s_1", 13,
                "artifact.created", Map.of("path", "../secret"));
        assertThat(normalizer.normalize(traversalArtifact).payload()).isEmpty();
    }

    private static void awaitContains(MvcResult result, String needle, long timeoutMs)
            throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (result.getResponse().getContentAsString().contains(needle)) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(result.getResponse().getContentAsString()).contains(needle);
    }

    private static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }
}
