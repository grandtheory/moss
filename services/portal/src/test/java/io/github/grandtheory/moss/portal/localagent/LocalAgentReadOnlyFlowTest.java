package io.github.grandtheory.moss.portal.localagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import cn.grandtheory.lattice.sdk.model.AgentRelation;
import cn.grandtheory.lattice.sdk.model.OperationSummary;
import cn.grandtheory.lattice.sdk.model.RelationStatus;
import io.github.grandtheory.moss.application.audit.PortalEventType;

class LocalAgentReadOnlyFlowTest {

    private LocalAgentTestSupport.FakeCaller caller;
    private LocalAgentTestSupport.Runtime runtime;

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
        // help 返回 14 个（模拟 owner allowlist），能力区只应展示只读的 3 类。
        caller.help.put("local-agent-alice", List.of(
                LocalAgentTestSupport.FakeCaller.summary("project.create"),
                LocalAgentTestSupport.FakeCaller.summary("session.message.append"),
                LocalAgentTestSupport.FakeCaller.summary("todo.list"),
                LocalAgentTestSupport.FakeCaller.summary("session.get"),
                LocalAgentTestSupport.FakeCaller.summary("project.list")));
        runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller);
        runtime.nodeFactory.handler = LocalAgentReadOnlyFlowTest::defaultOutcome;
    }

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        if (runtime != null) {
            runtime.close();
        }
    }

    @Test
    void sidebarAggregatesOnlyCurrentPrincipalOnlineProjectsAndAuditsInvocation() {
        LocalAgentViews.ProjectsResponse alice = runtime.service.projects("t_default", "p_alice");
        assertThat(alice.enabled()).isTrue();
        assertThat(alice.agents()).containsExactly(
                new LocalAgentViews.AgentSummary("local-agent-alice", "家里的开发机", "CONNECTED"));
        assertThat(alice.projects()).containsExactly(new LocalAgentViews.ProjectSummary(
                "local-agent-alice", "家里的开发机", "t_1", "个人笔记", false,
                "2026-12-27T09:10:00Z"));
        assertThat(caller.relationCalls).containsOnly("main@p_alice");
        assertThat(runtime.nodeFactory.nodes).hasSize(1);
        assertThat(runtime.nodeFactory.nodes.get(0).invocations)
                .extracting(inv -> inv.targetAgentId + ":" + inv.operation)
                .containsExactly("local-agent-alice:project.list");
        assertThat(runtime.auditCollector.events)
                .anyMatch(event -> event.type() == PortalEventType.LOCAL_AGENT_INVOKED
                        && "p_alice".equals(event.principalId())
                        && event.detail().contains("op=project.list")
                        && event.detail().contains("result=OK"));

        LocalAgentViews.ProjectsResponse bob = runtime.service.projects("t_default", "p_bob");
        assertThat(bob.agents()).extracting(LocalAgentViews.AgentSummary::agentId)
                .containsExactly("local-agent-bob");
        assertThat(bob.projects()).extracting(LocalAgentViews.ProjectSummary::projectId)
                .containsExactly("t_1");
        assertThat(caller.relationCalls).contains("main@p_bob");
    }

    @Test
    void nonProjectAndRevokedTargetsAreFilteredAndDirectRequestsDenied() {
        caller.descriptors.put("other-agent", LocalAgentTestSupport.descriptor(
                "other-agent", "别的 Agent", "ONLINE", "other.type", null));
        caller.descriptors.put("revoked-agent", LocalAgentTestSupport.descriptor(
                "revoked-agent", "已撤销", "ONLINE",
                MainAgentProfileFactory.PROJECT_AGENT_TYPE, Instant.parse("2026-12-27T01:00:00Z")));
        caller.relations.put("main@p_alice", List.of(
                LocalAgentTestSupport.relation("rel-a", "local-agent-alice", "main@p_alice",
                        RelationStatus.ACTIVE),
                LocalAgentTestSupport.relation("rel-other", "other-agent", "main@p_alice",
                        RelationStatus.ACTIVE),
                LocalAgentTestSupport.relation("rel-revoked", "revoked-agent", "main@p_alice",
                        RelationStatus.ACTIVE),
                LocalAgentTestSupport.relation("rel-suspended", "local-agent-bob", "main@p_alice",
                        RelationStatus.SUSPENDED)));

        LocalAgentViews.ProjectsResponse response = runtime.service.projects("t_default", "p_alice");
        assertThat(response.agents()).extracting(LocalAgentViews.AgentSummary::agentId)
                .containsExactly("local-agent-alice");

        for (String target : List.of("other-agent", "revoked-agent", "local-agent-bob")) {
            assertThatThrownBy(() -> runtime.service.projectDetail(
                    "t_default", "p_alice", target, "t_1"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.FORBIDDEN);
        }
        assertThat(LocalAgentTestSupport.texts(runtime.auditCollector.events,
                PortalEventType.LOCAL_AGENT_DENIED))
                .anyMatch(text -> text.contains("agent=other-agent")
                        && text.contains("reason=TARGET_NOT_PROJECT_AGENT"))
                .anyMatch(text -> text.contains("agent=revoked-agent")
                        && text.contains("reason=TARGET_REVOKED"))
                .anyMatch(text -> text.contains("agent=local-agent-bob")
                        && text.contains("reason=NO_EDGE"));
        assertThat(runtime.nodeFactory.nodes).hasSize(1);
        assertThat(runtime.nodeFactory.nodes.get(0).invocations)
                .extracting(inv -> inv.targetAgentId + ":" + inv.operation)
                .containsExactly("local-agent-alice:project.list");
    }

    @Test
    void writeOperationsAreRejectedBeforeAnyLatticeAccess() {
        int beforeRelations = caller.relationCalls.size();
        int beforeDescribe = caller.describeCalls.size();
        for (String write : List.of("project.create", "session.create",
                "session.message.append", "session.rename", "session.markRead",
                "session.cancel", "todo.create", "todo.update",
                "session.events.subscribe")) {
            assertThatThrownBy(() -> runtime.operations.invokeReadOnly(
                    "t_default", "p_alice", "local-agent-alice", write, Map.of()))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.WRITE_FORBIDDEN);
        }
        assertThat(caller.relationCalls).hasSize(beforeRelations);
        assertThat(caller.describeCalls).hasSize(beforeDescribe);
        assertThat(runtime.nodeFactory.nodes).isEmpty();
        assertThat(LocalAgentTestSupport.texts(runtime.auditCollector.events,
                PortalEventType.LOCAL_AGENT_DENIED))
                .allMatch(text -> text.contains("reason=WRITE_OPERATION")
                        || text.contains("reason=OPERATION_NOT_ALLOWED"));
    }

    @Test
    void readOnlyOperationsUseCurrentUserNodeAndProjectSafeFields() {
        LocalAgentViews.ProjectDetailResponse detail = runtime.service.projectDetail(
                "t_default", "p_alice", "local-agent-alice", "t_1");
        assertThat(detail.project().projectId()).isEqualTo("t_1");
        assertThat(detail.project().title()).isEqualTo("个人笔记");
        assertThat(detail.agent().agentName()).isEqualTo("家里的开发机");

        LocalAgentViews.Page<LocalAgentViews.SessionDto> sessions = runtime.service.sessions(
                "t_default", "p_alice", "local-agent-alice", "t_1", null, 20);
        assertThat(sessions.items()).hasSize(1);
        assertThat(sessions.items().get(0).sessionId()).isEqualTo("s_1");
        assertThat(sessions.items().get(0).lastTurn().finalTextPreview()).isEqualTo("已整理 5 条笔记。");

        LocalAgentViews.Page<LocalAgentViews.TodoDto> todosOpen = runtime.service.todos(
                "t_default", "p_alice", "local-agent-alice", "t_1", null, null, 20);
        assertThat(todosOpen.items()).hasSize(1);
        assertThat(todosOpen.items().get(0).todoId()).isEqualTo("att_1");
        assertThat(todosOpen.items().get(0).title()).isEqualTo("确认发布范围");

        LocalAgentViews.Page<LocalAgentViews.TodoDto> todosAll = runtime.service.todos(
                "t_default", "p_alice", "local-agent-alice", "t_1", "all", null, null);
        assertThat(todosAll.items()).hasSize(1);

        LocalAgentViews.SessionDetailResponse session = runtime.service.sessionDetail(
                "t_default", "p_alice", "local-agent-alice", "s_1");
        assertThat(session.session().title()).isEqualTo("整理本周笔记");

        LocalAgentViews.AgentInfoResponse info = runtime.service.agentInfo(
                "t_default", "p_alice", "local-agent-alice");
        assertThat(info.status()).isEqualTo("CONNECTED");
        assertThat(info.capabilities().available()).isTrue();
        assertThat(info.capabilities().items())
                .containsExactly("project", "session", "todo");

        assertThat(runtime.nodeFactory.nodes.get(0).invocations)
                .extracting(inv -> inv.targetAgentId + ":" + inv.operation)
                .containsExactly(
                        "local-agent-alice:project.get",
                        "local-agent-alice:session.list",
                        "local-agent-alice:todo.list",
                        "local-agent-alice:todo.list",
                        "local-agent-alice:session.get");
        assertThat(runtime.nodeFactory.nodes.get(0).invocations.get(2).args)
                .containsEntry("state", "OPEN");
        assertThat(runtime.nodeFactory.nodes.get(0).invocations.get(3).args)
                .containsEntry("state", "all");
    }

    @Test
    void outcomeErrorsMapAndPreserveOfflineDegrade() {
        runtime.nodeFactory.handler = call -> {
            if ("project.get".equals(call.operation)) {
                return CompletableFuture.completedFuture(
                        LocalAgentTestSupport.failure("E_PROJECT_NOT_FOUND", "missing"));
            }
            if ("session.get".equals(call.operation)) {
                return CompletableFuture.completedFuture(
                        LocalAgentTestSupport.failure("E_FORBIDDEN", "denied"));
            }
            if ("todo.list".equals(call.operation)) {
                return CompletableFuture.completedFuture(
                        LocalAgentTestSupport.failure("E_UNAVAILABLE", "down"));
            }
            return CompletableFuture.completedFuture(
                    new cn.grandtheory.lattice.sdk.model.CommandOutcome(
                            "cmd", "corr", "SUCCEEDED", false, Map.of("accepted", true),
                            null, null, null));
        };
        assertThatThrownBy(() -> runtime.service.projectDetail(
                "t_default", "p_alice", "local-agent-alice", "t_1"))
                .extracting("code").isEqualTo(LocalAgentErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> runtime.service.sessionDetail(
                "t_default", "p_alice", "local-agent-alice", "s_1"))
                .extracting("code").isEqualTo(LocalAgentErrorCode.FORBIDDEN);
        assertThatThrownBy(() -> runtime.service.todos(
                "t_default", "p_alice", "local-agent-alice", "t_1", "OPEN", null, null))
                .extracting("code").isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
        runtime.nodeFactory.nodes.get(0).handler = call -> CompletableFuture.completedFuture(
                new cn.grandtheory.lattice.sdk.model.CommandOutcome(
                        "cmd", "corr", "SUCCEEDED", false, Map.of("accepted", true),
                        null, null, null));
        assertThatThrownBy(() -> runtime.service.projectDetail(
                "t_default", "p_alice", "local-agent-alice", "t_1"))
                .extracting("code").isEqualTo(LocalAgentErrorCode.PROTOCOL);

        caller.descriptors.put("local-agent-alice",
                LocalAgentTestSupport.projectAgent("local-agent-alice", "家里的开发机", "OFFLINE"));
        LocalAgentViews.ProjectsResponse offline = runtime.service.projects("t_default", "p_alice");
        assertThat(offline.agents()).containsExactly(
                new LocalAgentViews.AgentSummary("local-agent-alice", "家里的开发机", "OFFLINE"));
        assertThat(offline.projects()).isEmpty();
        assertThatThrownBy(() -> runtime.service.projectDetail(
                "t_default", "p_alice", "local-agent-alice", "t_1"))
                .isInstanceOf(LocalAgentException.class)
                .satisfies(error -> {
                    LocalAgentException local = (LocalAgentException) error;
                    assertThat(local.code()).isEqualTo(LocalAgentErrorCode.OFFLINE);
                    assertThat(local.extra()).containsKey("agent");
                });
        LocalAgentViews.AgentInfoResponse info = runtime.service.agentInfo(
                "t_default", "p_alice", "local-agent-alice");
        assertThat(info.status()).isEqualTo("OFFLINE");
        assertThat(info.capabilities().available()).isFalse();
    }

    @Test
    void sidebarAgentFailureIsIsolatedAndLatticeFailureIsExplicit() {
        caller.descriptors.put("local-agent-alice-2",
                LocalAgentTestSupport.projectAgent("local-agent-alice-2", "另一台", "ONLINE"));
        caller.relations.put("main@p_alice", List.of(
                LocalAgentTestSupport.relation("rel-a", "local-agent-alice", "main@p_alice",
                        RelationStatus.ACTIVE),
                LocalAgentTestSupport.relation("rel-a2", "local-agent-alice-2", "main@p_alice",
                        RelationStatus.ACTIVE)));
        runtime.nodeFactory.handler = call -> {
            if ("local-agent-alice-2".equals(call.targetAgentId)) {
                return CompletableFuture.completedFuture(
                        LocalAgentTestSupport.failure("E_UNAVAILABLE", "down"));
            }
            return defaultOutcome(call);
        };
        LocalAgentViews.ProjectsResponse response = runtime.service.projects("t_default", "p_alice");
        assertThat(response.agents()).containsExactlyInAnyOrder(
                new LocalAgentViews.AgentSummary("local-agent-alice", "家里的开发机", "CONNECTED"),
                new LocalAgentViews.AgentSummary("local-agent-alice-2", "另一台", "UNAVAILABLE"));
        assertThat(response.projects()).extracting(LocalAgentViews.ProjectSummary::agentId)
                .containsExactly("local-agent-alice");

        caller.relationsFailure = LocalAgentException.unavailable("Lattice down");
        assertThatThrownBy(() -> runtime.service.projects("t_default", "p_alice"))
                .extracting("code").isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
    }

    @Test
    void controllerProjectionAndErrorBodyFollowAuthoritativeShape() {
        LocalAgentApiController controller = new LocalAgentApiController(runtime.service, runtime.sse, LocalAgentTestSupport.portalProperties());
        ResponseEntity<LocalAgentViews.ProjectsResponse> projects =
                controller.projects(LocalAgentTestSupport.user("p_alice"));
        assertThat(projects.getHeaders().getCacheControl()).isEqualTo("no-store");
        assertThat(projects.getBody().enabled()).isTrue();
        assertThat(projects.getBody().projects()).hasSize(1);

        ResponseEntity<LocalAgentViews.ProjectDetailResponse> detail = controller.project(
                LocalAgentTestSupport.user("p_alice"), "local-agent-alice", "t_1");
        assertThat(detail.getBody().project().description()).isEqualTo("笔记说明");
        assertThat(detail.getBody().project().toString()).doesNotContain("secret");

        ResponseEntity<LocalAgentViews.Page<LocalAgentViews.SessionDto>> sessions =
                controller.sessions(LocalAgentTestSupport.user("p_alice"),
                        "local-agent-alice", "t_1", null, 20);
        assertThat(sessions.getBody().items()).hasSize(1);
        assertThat(sessions.getBody().items().get(0).toString())
                .doesNotContain("server-internal");

        LocalAgentExceptionHandler handler = new LocalAgentExceptionHandler();
        ResponseEntity<Map<String, Object>> error = handler.handle(
                new LocalAgentException(LocalAgentErrorCode.OFFLINE, "offline", true,
                        Map.of("agent", Map.of("agentId", "local-agent-alice",
                                "agentName", "家里的开发机", "status", "OFFLINE"))));
        assertThat(error.getStatusCode().value()).isEqualTo(503);
        assertThat(error.getBody()).containsKey("agent");
        assertThat(((Map<?, ?>) error.getBody().get("error")).get("code"))
                .isEqualTo("E_LOCAL_AGENT_OFFLINE");

        ResponseEntity<Map<String, Object>> unexpected = handler.unexpected(
                new IllegalStateException("secret-internal-detail"),
                new org.springframework.mock.web.MockHttpServletResponse());
        assertThat(unexpected.getStatusCode().value()).isEqualTo(500);
        Map<?, ?> unexpectedError = (Map<?, ?>) unexpected.getBody().get("error");
        assertThat(unexpectedError.get("code")).isEqualTo("E_LOCAL_AGENT_INTERNAL");
        assertThat(unexpectedError.get("message")).isEqualTo("本地 Agent 内部错误");
        assertThat(unexpectedError.get("retryable")).isEqualTo(false);
        assertThat(unexpected.getBody().toString()).doesNotContain("secret-internal-detail");

        org.springframework.mock.web.MockHttpServletResponse sse =
                new org.springframework.mock.web.MockHttpServletResponse();
        sse.setContentType("text/event-stream;charset=UTF-8");
        assertThat(handler.unexpected(new IllegalStateException("sse-closed"), sse)).isNull();

        assertThatThrownBy(() -> controller.sessions(
                LocalAgentTestSupport.user("p_alice"), "local-agent-alice", "t_1", null, 0))
                .isInstanceOf(LocalAgentException.class)
                .extracting("code").isEqualTo(LocalAgentErrorCode.VALIDATION);
    }

    @Test
    void relationsNotFoundEnsuresMainInstanceThenRetriesOnce() {
        caller.relationsNotFoundRemaining.set(1);
        caller.relations.put("main@p_alice", List.of());
        LocalAgentViews.ProjectsResponse response = runtime.service.projects("t_default", "p_alice");
        assertThat(response.enabled()).isTrue();
        assertThat(response.agents()).isEmpty();
        assertThat(runtime.adminServer.registerAgentIds).containsExactly("main@p_alice");
        assertThat(runtime.adminServer.rotateCount.get()).isZero();
        assertThat(runtime.nodeFactory.nodes).isEmpty();
        assertThat(caller.relationCalls).containsExactly("main@p_alice", "main@p_alice");
    }

    @Test
    void revokedMainInstanceAfterRelationsNotFoundIsUnavailableNot404() {
        caller.relationsNotFoundRemaining.set(1);
        runtime.adminServer.registered.add("main@p_dave");
        caller.descriptors.put("main@p_dave", LocalAgentTestSupport.descriptor(
                "main@p_dave", "Moss Main Agent", "OFFLINE",
                MainAgentProfileFactory.AGENT_TYPE, Instant.parse("2026-12-27T09:00:00Z")));
        assertThatThrownBy(() -> runtime.service.projects("t_default", "p_dave"))
                .isInstanceOf(LocalAgentException.class)
                .extracting("code")
                .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
        assertThat(runtime.adminServer.rotateCount.get()).isZero();
        assertThat(runtime.nodeFactory.nodes).isEmpty();
    }

    @Test
    void writeOperationsStillRejectedBeforeDisabledCheck() throws Exception {
        LocalAgentTestSupport.FakeCaller disabledCaller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime disabledRuntime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.disabled(), disabledCaller)) {
            assertThatThrownBy(() -> disabledRuntime.operations.invokeReadOnly(
                    "t_default", "p_alice", "local-agent-alice", "project.create", Map.of()))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.WRITE_FORBIDDEN);
            assertThat(LocalAgentTestSupport.texts(disabledRuntime.auditCollector.events,
                    PortalEventType.LOCAL_AGENT_DENIED))
                    .anyMatch(text -> text.contains("reason=WRITE_OPERATION"));
            assertThatThrownBy(() -> disabledRuntime.operations.invokeReadOnly(
                    "t_default", "p_alice", "local-agent-alice", "project.list", Map.of()))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.DISABLED);
        }
    }

    private static CompletableFuture<cn.grandtheory.lattice.sdk.model.CommandOutcome> defaultOutcome(
            LocalAgentTestSupport.Invocation call) {
        Map<String, Object> payload = switch (call.operation) {
            case "project.list", "session.list", "todo.list" -> {
                Map<String, Object> page = new LinkedHashMap<>();
                page.put("nextCursor", null);
                page.put("items", switch (call.operation) {
                    case "project.list" -> List.of(project("t_1"));
                    case "session.list" -> List.of(session("s_1"));
                    default -> List.of(todo("att_1"));
                });
                yield page;
            }
            case "project.get" -> project("t_1");
            case "session.get" -> session("s_1");
            default -> Map.of();
        };
        return CompletableFuture.completedFuture(LocalAgentTestSupport.success(payload));
    }

    private static Map<String, Object> project(String id) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("projectId", id);
        map.put("title", "个人笔记");
        map.put("description", "笔记说明");
        map.put("instructions", "secret-instructions");
        map.put("relativePath", "tasks/t_1");
        map.put("archived", false);
        map.put("createdAt", "2026-12-27T09:00:00Z");
        map.put("updatedAt", "2026-12-27T09:10:00Z");
        map.put("archivedAt", null);
        map.put("nodeId", "server-internal");
        return map;
    }

    private static Map<String, Object> session(String id) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("sessionId", id);
        map.put("projectId", "t_1");
        map.put("parentSessionId", "s_main");
        map.put("role", "WORKER");
        map.put("status", "ENDED");
        map.put("title", "整理本周笔记");
        map.put("subagentLabel", null);
        map.put("nodeId", "server-internal");
        map.put("running", false);
        map.put("lastActiveAt", "2026-12-27T09:14:00Z");
        map.put("lastEventSequence", 42);
        map.put("lastReadSequence", 40);
        map.put("unread", true);
        map.put("lastTurn", Map.of(
                "turnId", "turn_1",
                "status", "FINISHED",
                "finalTextPreview", "已整理 5 条笔记。",
                "error", "",
                "endedAt", "2026-12-27T09:14:00Z"));
        return map;
    }

    private static Map<String, Object> todo(String id) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("todoId", id);
        map.put("projectId", "t_1");
        map.put("sessionId", "s_1");
        map.put("producer", "moss.project-agent");
        map.put("kind", "TODO");
        map.put("state", "OPEN");
        map.put("title", "确认发布范围");
        map.put("body", "请确认是否包含 staging。");
        map.put("payload", Map.of("secret", "drop-me"));
        map.put("actions", List.of());
        map.put("createdAt", "2026-12-27T09:14:00Z");
        return map;
    }
}
