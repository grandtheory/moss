package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TaskStatus;

/** tasks 表的 JDBC 实现。 */
public final class JdbcTaskStore implements TaskStore {

    private static final String COLUMNS = """
            task_id, tenant_id, principal_id, workspace_id, title, goal, acceptance,
            status, relative_path, created_at, updated_at, archived_at
            """;

    private final JdbcConnections connections;

    public JdbcTaskStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Task create(Task task) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO tasks (
                        task_id, tenant_id, principal_id, workspace_id, title, goal,
                        acceptance, status, relative_path, created_at, updated_at, archived_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                bind(statement, task);
                statement.executeUpdate();
                return task;
            }
        });
    }

    @Override
    public Optional<Task> find(String taskId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM tasks WHERE task_id = ?")) {
                statement.setString(1, taskId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<Task> list(String tenantId, String principalId, Set<TaskStatus> statuses) {
        return connections.with(connection -> {
            String filter = statuses == null || statuses.isEmpty()
                    ? ""
                    : " AND status IN (" + statuses.stream()
                    .map(status -> "?")
                    .collect(Collectors.joining(", ")) + ")";
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM tasks
                    WHERE tenant_id = ? AND principal_id = ?""" + filter + """

                    ORDER BY updated_at DESC, task_id
                    """)) {
                int index = 1;
                statement.setString(index++, tenantId);
                statement.setString(index++, principalId);
                if (statuses != null) {
                    for (TaskStatus status : statuses) {
                        statement.setString(index++, status.name());
                    }
                }
                try (ResultSet rows = statement.executeQuery()) {
                    List<Task> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public void update(Task task) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    UPDATE tasks SET
                        title = ?, goal = ?, acceptance = ?, status = ?,
                        relative_path = ?, updated_at = ?, archived_at = ?
                    WHERE task_id = ?
                    """)) {
                statement.setString(1, task.title());
                statement.setString(2, task.goal());
                statement.setString(3, task.acceptance());
                statement.setString(4, task.status().name());
                statement.setString(5, task.relativePath());
                statement.setTimestamp(6, Timestamp.from(task.updatedAt()));
                statement.setTimestamp(7, task.archivedAt() == null
                        ? null : Timestamp.from(task.archivedAt()));
                statement.setString(8, task.taskId());
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("Task 不存在: " + task.taskId());
                }
                return null;
            }
        });
    }

    private static void bind(java.sql.PreparedStatement statement, Task task)
            throws SQLException {
        statement.setString(1, task.taskId());
        statement.setString(2, task.tenantId());
        statement.setString(3, task.principalId());
        statement.setString(4, task.workspaceId());
        statement.setString(5, task.title());
        statement.setString(6, task.goal());
        statement.setString(7, task.acceptance());
        statement.setString(8, task.status().name());
        statement.setString(9, task.relativePath());
        statement.setTimestamp(10, Timestamp.from(task.createdAt()));
        statement.setTimestamp(11, Timestamp.from(task.updatedAt()));
        statement.setTimestamp(12, task.archivedAt() == null
                ? null : Timestamp.from(task.archivedAt()));
    }

    private static Task map(ResultSet rows) throws SQLException {
        Timestamp archived = rows.getTimestamp("archived_at");
        return new Task(
                rows.getString("task_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("workspace_id"),
                rows.getString("title"),
                rows.getString("goal"),
                rows.getString("acceptance"),
                TaskStatus.valueOf(rows.getString("status")),
                rows.getString("relative_path"),
                rows.getTimestamp("created_at").toInstant(),
                rows.getTimestamp("updated_at").toInstant(),
                archived == null ? null : archived.toInstant());
    }
}
