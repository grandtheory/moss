package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import io.github.grandtheory.moss.adapter.postgres.PostgresSettings;
import io.github.grandtheory.moss.projectagent.api.OperationException;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.ControllableTurnExecutor;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport.Fixture;

/** T4.4：PostgreSQL V14 迁移后的标题/已读/事件/幂等记录跨重启持久。 */
@Testcontainers(disabledWithoutDocker = true)
class ProjectAgentPostgresPersistenceTest {

    @Container
    static final PostgreSQLContainer<?> POSTGRES =
            new PostgreSQLContainer<>("postgres:16")
                    .withDatabaseName("moss_project_agent_test")
                    .withUsername("moss")
                    .withPassword("moss");

    @TempDir
    Path tempDir;

    @Test
    void sessionTitleReadCursorTodoAndMessageIdempotencySurviveRestart() throws Exception {
        PostgresSettings settings = new PostgresSettings(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4);
        Path storage = tempDir.resolve("pg-storage");
        String projectId;
        String sessionId;
        String turnId;
        String messageId;
        long readSeq;
        String todoId;
        ControllableTurnExecutor firstExecutor = new ControllableTurnExecutor();
        try (Fixture first = ProjectAgentTestSupport.open(storage, "happy",
                firstExecutor, settings)) {
            projectId = createProject(first, "PG 重启项目");
            sessionId = createSession(first, projectId, "重启前的标题");
            first.invoke("session.rename", Map.of("sessionId", sessionId, "title", "重启标题"));
            Map<String, Object> accepted = cast(first.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "hello pg",
                            "requestId", "req-persist")).payload());
            assertThat(accepted).containsEntry("accepted", true);
            turnId = (String) accepted.get("turnId");
            messageId = (String) accepted.get("messageId");
            assertThat(firstExecutor.calls).hasSize(1);
            Map<String, Object> todo = cast(first.invoke("todo.create", Map.of(
                    "projectId", projectId, "sessionId", sessionId,
                    "title", "PG 待办", "dedupeKey", "pg-dedupe")).payload());
            todoId = (String) todo.get("todoId");
            Map<String, Object> read = cast(first.invoke("session.markRead",
                    Map.of("sessionId", sessionId)).payload());
            readSeq = ((Number) read.get("lastReadSequence")).longValue();
            assertThat(readSeq).isPositive();
            assertThat(read).containsEntry("unread", false);
        }

        ControllableTurnExecutor secondExecutor = new ControllableTurnExecutor();
        try (Fixture second = ProjectAgentTestSupport.open(storage, "happy",
                secondExecutor, settings)) {
            assertThat(cast(second.invoke("project.get",
                    Map.of("projectId", projectId)).payload()))
                    .containsEntry("title", "PG 重启项目");
            Map<String, Object> session = cast(second.invoke("session.get",
                    Map.of("sessionId", sessionId)).payload());
            assertThat(session).containsEntry("title", "重启标题")
                    .containsEntry("lastReadSequence", readSeq)
                    .containsEntry("unread", false);
            assertThat(session.get("lastEventSequence")).isInstanceOf(Number.class);
            assertThat(cast(second.invoke("project.get", Map.of("projectId", projectId))
                    .payload())).containsEntry("projectId", projectId);

            List<Map<String, Object>> todos = items(cast(second.invoke("todo.list",
                    Map.of("projectId", projectId)).payload()));
            assertThat(todos).extracting(item -> item.get("todoId")).containsExactly(todoId);

            // 重启后同 (sessionId, requestId) 同 message 返回原 turnId/messageId，不再启动 DSH。
            Map<String, Object> replay = cast(second.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "hello pg",
                            "requestId", "req-persist")).payload());
            assertThat(replay).containsEntry("turnId", turnId)
                    .containsEntry("messageId", messageId)
                    .containsEntry("accepted", true);
            assertThat(secondExecutor.calls).isEmpty();
            long messageEvents = second.events.listAfter(sessionId, 0, 100).stream()
                    .filter(event -> event.type()
                            == io.github.grandtheory.moss.domain.SessionEventType.MESSAGE_APPENDED)
                    .count();
            assertThat(messageEvents).isEqualTo(1);

            assertThatThrownBy(() -> second.invoke("session.message.append",
                    Map.of("sessionId", sessionId, "message", "different pg",
                            "requestId", "req-persist")))
                    .isInstanceOfSatisfying(OperationException.class, error ->
                            assertThat(error.code()).isEqualTo("E_CONFLICT"));
            assertThat(secondExecutor.calls).isEmpty();
        }
    }

    private static String createProject(Fixture f, String title) {
        return (String) cast(f.invoke("project.create", Map.of("title", title)).payload())
                .get("projectId");
    }

    @Test
    void disabledPrincipalIsRejectedBeforeOperations() throws Exception {
        PostgresSettings settings = new PostgresSettings(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword(), 4);
        ControllableTurnExecutor executor = new ControllableTurnExecutor();
        try (Fixture f = ProjectAgentTestSupport.open(tempDir.resolve("pg-disabled"),
                "happy", executor, settings)) {
            createProject(f, "停用前项目");
            try (io.github.grandtheory.moss.adapter.postgres.PostgresDatabase database =
                         io.github.grandtheory.moss.adapter.postgres.PostgresDatabase.open(settings)) {
                database.connections().with(connection -> {
                    try (var statement = connection.prepareStatement(
                            "UPDATE principals SET status = 'DISABLED' WHERE tenant_id = ? AND principal_id = ?")) {
                        statement.setString(1, f.identity.tenantId());
                        statement.setString(2, f.identity.principalId());
                        statement.executeUpdate();
                    }
                    return null;
                });
            }
            assertThatThrownBy(() -> f.invoke("project.list", Map.of()))
                    .isInstanceOf(io.github.grandtheory.moss.domain.TenancyAccessException.class);
            assertThatThrownBy(() -> f.invoke("project.create", Map.of("title", "停用后项目")))
                    .isInstanceOf(io.github.grandtheory.moss.domain.TenancyAccessException.class);
        }
    }

    private static String createSession(Fixture f, String projectId, String title) {
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("projectId", projectId);
        if (title != null) {
            args.put("title", title);
        }
        return (String) cast(f.invoke("session.create", args).payload()).get("sessionId");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> cast(Object value) {
        return (Map<String, Object>) value;
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> items(Map<String, Object> page) {
        return (List<Map<String, Object>>) page.get("items");
    }
}
