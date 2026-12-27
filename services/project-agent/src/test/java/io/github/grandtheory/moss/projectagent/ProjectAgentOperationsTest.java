package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.AttentionEnvelope;
import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.ControllableTurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.Fixture;

/** T4 / T6 / T3.2 参数校验：project/session/todo 模型复用与隔离。 */
class ProjectAgentOperationsTest {

    @TempDir
    Path tempDir;

    @Test
    void allCatalogOperationsRejectMissingRequiredWrongTypeAndUnknownFields() throws Exception {
        try (Fixture f = open("validation-matrix", new ControllableTurnExecutor())) {
            for (var descriptor : io.github.grandtheory.moss.projectagent.catalog
                    .ProjectOperationCatalog.descriptors()) {
                Map<String, Object> schema = descriptor.inputSchema();
                @SuppressWarnings("unchecked")
                Map<String, Object> properties = (Map<String, Object>) schema.get("properties");
                @SuppressWarnings("unchecked")
                List<String> required = (List<String>) schema.getOrDefault("required", List.of());
                if (!required.isEmpty()) {
                    assertThatThrownBy(() -> f.invoke(descriptor.name(), Map.of()))
                            .as(descriptor.name() + " missing required")
                            .isInstanceOf(OperationException.class)
                            .extracting(error -> ((OperationException) error).code())
                            .isEqualTo("E_VALIDATION");
                }
                assertThatThrownBy(() -> f.invoke(descriptor.name(), Map.of("__unknown__", true)))
                        .as(descriptor.name() + " unknown field")
                        .isInstanceOf(OperationException.class)
                        .extracting(error -> ((OperationException) error).code())
                        .isEqualTo("E_VALIDATION");
                String stringField = null;
                for (Map.Entry<String, Object> entry : properties.entrySet()) {
                    Object propSchema = entry.getValue();
                    if (propSchema instanceof Map<?, ?> prop && prop.get("type") instanceof String type
                            && "string".equals(type)) {
                        stringField = entry.getKey();
                        break;
                    }
                    if (propSchema instanceof Map<?, ?> prop && prop.get("type") instanceof List<?> types
                            && types.contains("string")) {
                        stringField = entry.getKey();
                        break;
                    }
                }
                if (stringField == null && !required.isEmpty()) {
                    stringField = required.getFirst();
                }
                final String wrongField = stringField;
                if (wrongField != null) {
                    assertThatThrownBy(() -> f.invoke(descriptor.name(),
                            Map.of(wrongField, 12345)))
                            .as(descriptor.name() + " wrong type")
                            .isInstanceOf(OperationException.class)
                            .extracting(error -> ((OperationException) error).code())
                            .isEqualTo("E_VALIDATION");
                }
            }
        }
    }

    @Test
    void projectCrudPaginationArchiveAndOwnership() throws Exception {
        try (Fixture f = open("projects", new ControllableTurnExecutor())) {
            Map<String, Object> first = f.invoke("project.create", Map.of(
                    "title", " 登录问题排查 ", "description", "  ", "instructions", "步骤"))
                    .payload() instanceof Map<?, ?> m ? cast(m) : null;
            assertThat(first).isNotNull();
            assertThat(first).containsEntry("title", "登录问题排查");
            assertThat(first).containsEntry("description", null);
            assertThat(first).containsEntry("instructions", "步骤");
            assertThat(first).containsEntry("archived", false);
            String id1 = (String) first.get("projectId");
            assertThat(first).containsEntry("relativePath", "tasks/" + id1);
            assertThat(first).containsEntry("nodeId", "server");

            Map<String, Object> second = cast(f.invoke("project.create",
                    Map.of("title", "第二个项目")).payload());
            Map<String, Object> third = cast(f.invoke("project.create",
                    Map.of("title", "第三个项目")).payload());
            String id2 = (String) second.get("projectId");
            String id3 = (String) third.get("projectId");

            Map<String, Object> page1 = cast(f.invoke("project.list",
                    Map.of("limit", 2)).payload());
            assertThat(items(page1)).hasSize(2);
            assertThat(page1.get("nextCursor")).isNotNull();
            Map<String, Object> page2 = cast(f.invoke("project.list", Map.of(
                    "limit", 2, "cursor", page1.get("nextCursor"))).payload());
            assertThat(items(page2)).hasSize(1);
            assertThat(page2.get("nextCursor")).isNull();
            List<String> listedIds = new ArrayList<>();
            for (Map<String, Object> item : items(page1)) {
                listedIds.add((String) item.get("projectId"));
            }
            for (Map<String, Object> item : items(page2)) {
                listedIds.add((String) item.get("projectId"));
            }
            assertThat(listedIds).containsExactlyInAnyOrder(id1, id2, id3);

            f.tasks.archive(id2);
            assertThat(items(cast(f.invoke("project.list", Map.of("archived", "only")).payload())))
                    .extracting(item -> item.get("projectId")).containsExactly(id2);
            assertThat(items(cast(f.invoke("project.list", Map.of("archived", "hide")).payload())))
                    .extracting(item -> item.get("projectId")).containsExactlyInAnyOrder(id1, id3);

            assertThat(cast(f.invoke("project.get", Map.of("projectId", id1)).payload()))
                    .containsEntry("projectId", id1);
            assertCode(() -> f.invoke("project.get", Map.of("projectId", "t_missing")),
                    "E_PROJECT_NOT_FOUND");
            assertCode(() -> f.invoke("project.create",
                    Map.of("title", "x".repeat(201))), "E_VALIDATION");
            assertCode(() -> f.invoke("project.create",
                    Map.of("title", "ok", "description", "x".repeat(8001))), "E_VALIDATION");
            assertCode(() -> f.invoke("project.create",
                    Map.of("title", "ok", "unknown", 1)), "E_VALIDATION");
            assertCode(() -> f.invoke("project.list", Map.of("limit", 0)), "E_VALIDATION");
            assertCode(() -> f.invoke("project.list", Map.of("limit", 101)), "E_VALIDATION");
            assertCode(() -> f.invoke("project.list", Map.of("limit", "2")), "E_VALIDATION");
            assertCode(() -> f.invoke("project.list", Map.of("cursor", "not-base64")),
                    "E_VALIDATION");

            PrincipalContext bob = f.assembly.server().resolve("t_default", "cli", "bob", "Bob");
            Task bobTask = f.tasks.create(bob.principal(), bob.workspace(), "Bob 项目",
                    null, null);
            assertCode(() -> f.invoke("project.get", Map.of("projectId", bobTask.taskId())),
                    "E_PROJECT_NOT_FOUND");
            Map<String, Object> bobList = cast(f.invoke("project.list", Map.of()).payload());
            assertThat(items(bobList)).extracting(item -> item.get("projectId"))
                    .doesNotContain(bobTask.taskId());
        }
    }

    @Test
    void sessionCreateListRenameMarkReadAndIsolation() throws Exception {
        try (Fixture f = open("sessions", new ControllableTurnExecutor())) {
            String projectId = createProject(f, "会话项目");
            Map<String, Object> created = cast(f.invoke("session.create", Map.of(
                    "projectId", projectId, "title", "排查登录回归")).payload());
            assertThat(created).containsEntry("role", "WORKER")
                    .containsEntry("status", "ACTIVE")
                    .containsEntry("projectId", projectId)
                    .containsEntry("title", "排查登录回归")
                    .containsEntry("lastReadSequence", 0L)
                    .containsEntry("lastEventSequence", 0L)
                    .containsEntry("running", false)
                    .containsEntry("lastTurn", null);
            String sessionId = (String) created.get("sessionId");
            String mainId = (String) created.get("parentSessionId");
            assertThat(mainId).isNotNull();

            Map<String, Object> fetched = cast(f.invoke("session.get",
                    Map.of("sessionId", sessionId)).payload());
            long createdSeq = f.events.latestSeq(sessionId);
            assertThat(createdSeq).isPositive();
            assertThat(fetched).containsEntry("lastEventSequence", createdSeq)
                    .containsEntry("unread", true);
            assertThat(f.outbound.events).anySatisfy(wire ->
                    assertThat(wire.type()).isEqualTo("session.created"));

            // 直接插入不同 lastActiveAt 的 Worker 验证排序与分页。
            Instant base = Instant.parse("2026-12-26T10:00:00Z");
            f.sessions.adoptWorker(f.scope, "s_sort_a", projectId, mainId, null,
                    base.plusSeconds(30));
            f.sessions.adoptWorker(f.scope, "s_sort_b", projectId, mainId, null,
                    base.plusSeconds(10));
            Map<String, Object> page1 = cast(f.invoke("session.list",
                    Map.of("projectId", projectId, "limit", 2)).payload());
            assertThat(items(page1)).hasSize(2);
            assertThat(page1.get("nextCursor")).isNotNull();
            Map<String, Object> page2 = cast(f.invoke("session.list", Map.of(
                    "projectId", projectId, "limit", 2,
                    "cursor", page1.get("nextCursor"))).payload());
            assertThat(items(page1).size() + items(page2).size()).isEqualTo(3);
            List<String> order = new ArrayList<>();
            items(page1).forEach(item -> order.add((String) item.get("sessionId")));
            items(page2).forEach(item -> order.add((String) item.get("sessionId")));
            assertThat(order).containsSubsequence("s_sort_a", "s_sort_b");
            assertThat(order).doesNotHaveDuplicates();

            Map<String, Object> all = cast(f.invoke("session.list", Map.of()).payload());
            assertThat(items(all)).anySatisfy(item ->
                    assertThat(item).containsEntry("sessionId", mainId)
                            .containsEntry("role", "MAIN")
                            .containsEntry("projectId", null));

            // rename 幂等：值不变不重复发事件。
            long titleEventsBefore = countEvents(f, "session.title.changed");
            Map<String, Object> renamed = cast(f.invoke("session.rename",
                    Map.of("sessionId", sessionId, "title", "新标题")).payload());
            assertThat(renamed).containsEntry("title", "新标题");
            assertThat(countEvents(f, "session.title.changed"))
                    .isEqualTo(titleEventsBefore + 1);
            f.invoke("session.rename", Map.of("sessionId", sessionId, "title", "新标题"));
            assertThat(countEvents(f, "session.title.changed"))
                    .isEqualTo(titleEventsBefore + 1);
            assertCode(() -> f.invoke("session.rename",
                    Map.of("sessionId", sessionId, "title", " ")), "E_VALIDATION");

            // unread = 最近非 session.read 事件 > lastReadSeq；markRead 只增不减并 clamp。
            long latestBefore = f.events.latestSeq(sessionId);
            Map<String, Object> read1 = cast(f.invoke("session.markRead",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(read1).containsEntry("lastReadSequence", latestBefore)
                    .containsEntry("unread", false);
            Map<String, Object> readEvent = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "session.read").getLast();
            assertThat(((Number) readEvent.get("lastReadSequence")).longValue())
                    .isEqualTo(latestBefore);

            f.invoke("session.rename", Map.of("sessionId", sessionId, "title", "再次改名"));
            Map<String, Object> unread = cast(f.invoke("session.get",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(unread).containsEntry("unread", true)
                    .containsEntry("lastReadSequence", latestBefore);
            long eventsAfterRename = f.events.latestSeq(sessionId);
            f.invoke("session.markRead",
                    Map.of("sessionId", sessionId, "upToSequence", latestBefore));
            assertThat(f.events.latestSeq(sessionId)).isEqualTo(eventsAfterRename);

            Map<String, Object> clamped = cast(f.invoke("session.markRead",
                    Map.of("sessionId", sessionId, "upToSequence", 999_999)).payload());
            assertThat(clamped).containsEntry("lastReadSequence", eventsAfterRename)
                    .containsEntry("unread", false);
            assertCode(() -> f.invoke("session.markRead",
                    Map.of("sessionId", sessionId, "upToSequence", -1)), "E_VALIDATION");
            assertCode(() -> f.invoke("session.markRead",
                    Map.of("sessionId", sessionId, "upToSequence", "1")), "E_VALIDATION");
            assertCode(() -> f.invoke("session.get",
                    Map.of("sessionId", "s_missing")), "E_SESSION_NOT_FOUND");

            // 其他 Principal 的会话不可见。
            PrincipalContext bob = f.assembly.server().resolve("t_default", "cli", "bob", "Bob");
            SessionScope bobScope = new SessionScope("t_default", bob.principal().principalId(),
                    bob.workspace().workspaceId(), bob.agent().agentId());
            f.sessions.adoptRoot(bobScope, "s_bob_main", Instant.now());
            assertCode(() -> f.invoke("session.get", Map.of("sessionId", "s_bob_main")),
                    "E_SESSION_NOT_FOUND");
            assertThat(items(cast(f.invoke("session.list", Map.of()).payload())))
                    .extracting(item -> item.get("sessionId")).doesNotContain("s_bob_main");
        }
    }

    @Test
    void archivedProjectBlocksCreateAndAppend() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = open("archived", executor)) {
            String projectId = createProject(f, "归档项目");
            String sessionId = createSession(f, projectId, null);
            f.tasks.archive(projectId);
            assertCode(() -> f.invoke("session.create", Map.of("projectId", projectId)),
                    "E_PROJECT_ARCHIVED");
            assertCode(() -> f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", "hi", "requestId", "req-1")),
                    "E_PROJECT_ARCHIVED");
            assertThat(executor.calls).isEmpty();
        }
    }

    @Test
    void todoCreateDedupeUpdateListAndNamespace() throws Exception {
        try (Fixture f = open("todos", new ControllableTurnExecutor())) {
            String projectId = createProject(f, "待办项目");
            String sessionId = createSession(f, projectId, "待办会话");

            Map<String, Object> args = new LinkedHashMap<>();
            args.put("projectId", projectId);
            args.put("sessionId", sessionId);
            args.put("title", "确认发布范围");
            args.put("body", "请确认是否包含 staging");
            args.put("payload", Map.of("release", "v44"));
            args.put("actions", List.of(Map.of("id", "open", "label", "打开会话",
                    "target", "session")));
            args.put("dedupeKey", "release-scope-v44");
            args.put("expiresAt", Instant.now().plusSeconds(3600).toString());
            Map<String, Object> created = cast(f.invoke("todo.create", args).payload());
            assertThat(created).containsEntry("producer", "moss.project-agent")
                    .containsEntry("kind", "TODO")
                    .containsEntry("state", "OPEN")
                    .containsEntry("projectId", projectId)
                    .containsEntry("sessionId", sessionId)
                    .containsEntry("dismissible", true);
            assertThat(cast(created.get("payload"))).containsEntry("release", "v44");
            assertThat((List<?>) created.get("actions")).hasSize(1);
            String todoId = (String) created.get("todoId");

            Map<String, Object> duplicate = cast(f.invoke("todo.create", args).payload());
            assertThat(duplicate.get("todoId")).isEqualTo(todoId);
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "todo.created")).hasSize(1);
            Map<String, Object> createdEvent = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "todo.created").getFirst();
            assertThat(cast(createdEvent.get("todo"))).containsEntry("todoId", todoId);

            assertTodoInvalid(f, args, "title", " ", "E_VALIDATION");
            assertTodoInvalid(f, args, "body", "x".repeat(4001), "E_VALIDATION");
            assertTodoInvalid(f, args, "payload", "not-object", "E_VALIDATION");
            Map<String, Object> tooMany = new LinkedHashMap<>();
            for (int i = 0; i < 65; i++) {
                tooMany.put("k" + i, i);
            }
            assertTodoInvalid(f, args, "payload", tooMany, "E_VALIDATION");
            assertTodoInvalid(f, args, "payload", Map.of("blob", "x".repeat(17_000)),
                    "E_VALIDATION");
            assertTodoInvalid(f, args, "actions", "no", "E_VALIDATION");
            assertTodoInvalid(f, args, "expiresAt",
                    Instant.now().minusSeconds(5).toString(), "E_VALIDATION");
            assertTodoInvalid(f, args, "projectId", "t_missing", "E_PROJECT_NOT_FOUND");
            assertTodoInvalid(f, args, "sessionId", "s_missing", "E_SESSION_NOT_FOUND");
            String otherProject = createProject(f, "另一个项目");
            assertTodoInvalid(f, args, "projectId", otherProject, "E_VALIDATION");

            // 其他 producer 的 Attention 不进 todo.list。
            f.attention.emit(f.principal, new AttentionEnvelope(1, "moss.tools", "TOOL_APPROVAL",
                    "审批", "审批正文", projectId, sessionId, "[]", true, null, null, "null"));
            Map<String, Object> open = cast(f.invoke("todo.list",
                    Map.of("projectId", projectId)).payload());
            assertThat(items(open)).allSatisfy(item ->
                    assertThat(item).containsEntry("producer", "moss.project-agent"));
            Map<String, Object> all = cast(f.invoke("todo.list",
                    Map.of("state", "all", "projectId", projectId)).payload());
            assertThat(items(all)).hasSize(1);
            assertCode(() -> f.invoke("todo.list", Map.of("state", "bogus")),
                    "E_VALIDATION");
            assertCode(() -> f.invoke("todo.list",
                    Map.of("projectId", "t_missing")), "E_PROJECT_NOT_FOUND");
            assertCode(() -> f.invoke("todo.list",
                    Map.of("sessionId", "s_missing")), "E_SESSION_NOT_FOUND");

            Map<String, Object> updated = cast(f.invoke("todo.update",
                    Map.of("todoId", todoId, "state", "RESOLVED", "reason", "已确认"),
                    "main-agent:alice", "corr-9").payload());
            assertThat(updated).containsEntry("state", "RESOLVED")
                    .containsEntry("resolvedBy", "main-agent:alice");
            assertThat(updated.get("resolvedAt")).isNotNull();
            assertThat(ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "todo.resolved")).hasSize(1);
            Map<String, Object> resolvedList = cast(f.invoke("todo.list",
                    Map.of("state", "RESOLVED", "projectId", projectId)).payload());
            assertThat(items(resolvedList)).extracting(item -> item.get("todoId"))
                    .contains(todoId);
            assertThat(items(cast(f.invoke("todo.list",
                    Map.of("state", "OPEN", "projectId", projectId)).payload())))
                    .extracting(item -> item.get("todoId")).doesNotContain(todoId);
            assertCode(() -> f.invoke("todo.update",
                    Map.of("todoId", todoId, "state", "CANCELLED")), "E_TODO_NOT_OPEN");
            assertCode(() -> f.invoke("todo.update",
                    Map.of("todoId", todoId, "state", "OPEN")), "E_VALIDATION");
            assertCode(() -> f.invoke("todo.update",
                    Map.of("todoId", "att_missing", "state", "RESOLVED")),
                    "E_TODO_NOT_FOUND");

            Map<String, Object> noSessionArgs = new LinkedHashMap<>();
            noSessionArgs.put("projectId", projectId);
            noSessionArgs.put("title", "无会话待办");
            Map<String, Object> noSession = cast(f.invoke("todo.create", noSessionArgs).payload());
            assertThat(noSession).containsEntry("sessionId", null);
            long eventsBefore = f.outbound.events.size();
            Map<String, Object> cancelled = cast(f.invoke("todo.update",
                    Map.of("todoId", noSession.get("todoId"), "state", "CANCELLED"),
                    "", null).payload());
            assertThat(cancelled).containsEntry("state", "CANCELLED")
                    .containsEntry("resolvedBy", "unknown");
            assertThat(f.outbound.events.size()).isEqualTo(eventsBefore);
            assertThat(items(cast(f.invoke("todo.list",
                    Map.of("state", "CANCELLED", "projectId", projectId)).payload())))
                    .extracting(item -> item.get("todoId"))
                    .contains(noSession.get("todoId"));

            // 其他 producer 不得通过 todo.update 修改。
            AttentionEnvelope approval = new AttentionEnvelope(1, "moss.tools", "TOOL_APPROVAL",
                    "审批", null, projectId, sessionId, "[]", true, null, null, "null");
            String approvalId = f.attention.emit(f.principal, approval).attentionId();
            assertCode(() -> f.invoke("todo.update",
                    Map.of("todoId", approvalId, "state", "RESOLVED")),
                    "E_TODO_NOT_FOUND");

            // 跨 Principal 的 todo 对当前实例不可见、不可更新。
            PrincipalContext bob = f.assembly.server().resolve("t_default", "cli", "bob", "Bob");
            f.assembly.attentionPolicyService().register(bob.principal(), "moss.project-agent",
                    List.of(new io.github.grandtheory.moss.domain.AttentionPolicy(
                            "moss.project-agent", "TODO", true, null, null)));
            String bobTodoId = f.attention.emit(bob.principal(), new AttentionEnvelope(
                    1, "moss.project-agent", "TODO", "Bob 待办", null, null, null,
                    "[]", true, null, null, "null", null)).attentionId();
            assertCode(() -> f.invoke("todo.update",
                    Map.of("todoId", bobTodoId, "state", "RESOLVED")),
                    "E_TODO_NOT_FOUND");
            assertThat(items(cast(f.invoke("todo.list", Map.of("state", "all")).payload())))
                    .extracting(item -> item.get("todoId")).doesNotContain(bobTodoId);

            // 分页：创建 3 条再按 limit=2 翻页，跨页无重复。
            for (int i = 0; i < 3; i++) {
                f.invoke("todo.create", Map.of("projectId", projectId, "title", "分页 " + i));
            }
            Map<String, Object> todoPage1 = cast(f.invoke("todo.list",
                    Map.of("state", "OPEN", "projectId", projectId, "limit", 2)).payload());
            assertThat(items(todoPage1)).hasSize(2);
            assertThat(todoPage1.get("nextCursor")).isNotNull();
            Map<String, Object> todoPage2 = cast(f.invoke("todo.list", Map.of(
                    "state", "OPEN", "projectId", projectId, "limit", 2,
                    "cursor", todoPage1.get("nextCursor"))).payload());
            List<Object> ids = new ArrayList<>();
            items(todoPage1).forEach(item -> ids.add(item.get("todoId")));
            items(todoPage2).forEach(item -> ids.add(item.get("todoId")));
            assertThat(ids).doesNotHaveDuplicates();
            assertThat(ids).hasSize(3);
        }
    }

    @Test
    void approvalAttentionProjectsToApprovalEvents() throws Exception {
        try (Fixture f = open("approvals", new ControllableTurnExecutor())) {
            String projectId = createProject(f, "审批项目");
            String sessionId = createSession(f, projectId, null);
            var approval = f.attention.emit(f.principal,
                    new AttentionEnvelope(1, "moss.tools", "TOOL_APPROVAL",
                            "需要审批", "执行 bash", projectId, sessionId,
                            "[]", true, null, null, "null"));
            Map<String, Object> event = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "approval.requested").getFirst();
            assertThat(event).containsEntry("attentionId", approval.attentionId())
                    .containsEntry("projectId", projectId)
                    .containsEntry("producer", "moss.tools")
                    .containsEntry("kind", "TOOL_APPROVAL")
                    .containsEntry("title", "需要审批")
                    .containsEntry("state", "OPEN");
            f.attention.transition(f.principal, approval.attentionId(),
                    AttentionState.RESOLVED, "main-agent:alice", null);
            Map<String, Object> resolvedEvent = ProjectAgentTestSupport.eventsOfType(
                    f.outbound, "session:" + sessionId, "approval.resolved").getFirst();
            assertThat(resolvedEvent).containsEntry("state", "RESOLVED")
                    .containsEntry("attentionId", approval.attentionId());
        }
    }

    @Test
    void messageAppendValidationAndSessionEnded() throws Exception {
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = open("append-validation", executor)) {
            String projectId = createProject(f, "消息项目");
            String sessionId = createSession(f, projectId, null);
            assertCode(() -> f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", " ", "requestId", "r1")),
                    "E_VALIDATION");
            assertCode(() -> f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", "hi", "requestId", "bad id")),
                    "E_VALIDATION");
            assertCode(() -> f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", "x".repeat(33 * 1024),
                    "requestId", "r2")), "E_VALIDATION");
            assertCode(() -> f.invoke("session.message.append", Map.of(
                    "sessionId", "s_missing", "message", "hi", "requestId", "r3")),
                    "E_SESSION_NOT_FOUND");
            assertCode(() -> f.invoke("session.events.subscribe", Map.of(
                    "sessionId", sessionId, "sinceSequence", -1)), "E_VALIDATION");
            Map<String, Object> stream = cast(f.invoke("session.events.subscribe",
                    Map.of("sessionId", sessionId, "sinceSequence", 0)).payload());
            assertThat(stream).containsEntry("streamId", "session:" + sessionId)
                    .containsEntry("sessionId", sessionId)
                    .containsEntry("sinceSequence", 0L)
                    .containsEntry("replayable", true);
            assertThat(stream.get("latestSequence")).isInstanceOf(Number.class);

            f.sessions.end(sessionId);
            assertCode(() -> f.invoke("session.message.append", Map.of(
                    "sessionId", sessionId, "message", "hi", "requestId", "r4")),
                    "E_SESSION_ENDED");
            assertThat(executor.calls).isEmpty();
        }
    }

    private Fixture open(String name, ControllableTurnExecutor executor) throws Exception {
        return ProjectAgentTestSupport.open(tempDir.resolve(name), "happy", executor);
    }

    private static String createProject(Fixture f, String title) {
        return (String) cast(f.invoke("project.create", Map.of("title", title)).payload())
                .get("projectId");
    }

    private static String createSession(Fixture f, String projectId, String title) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("projectId", projectId);
        if (title != null) {
            args.put("title", title);
        }
        return (String) cast(f.invoke("session.create", args).payload()).get("sessionId");
    }

    private static long countEvents(Fixture f, String type) {
        return f.outbound.events.stream()
                .filter(wire -> type.equals(wire.type()))
                .count();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }

    private static void assertCode(Runnable action, String code) {
        assertThatThrownBy(action::run)
                .isInstanceOfSatisfying(OperationException.class,
                        error -> assertThat(error.code()).isEqualTo(code));
    }

    private static void assertTodoInvalid(Fixture f, Map<String, Object> base,
                                          String key, Object value, String code) {
        Map<String, Object> copy = new LinkedHashMap<>(base);
        copy.put(key, value);
        assertCode(() -> f.invoke("todo.create", copy), code);
    }
}
