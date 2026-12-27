package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Task;

/** tasks 表的 JDBC 实现；没有工作流状态，归档只由 archived_at 派生。 */
public final class JdbcTaskStore implements TaskStore {

    private static final String COLUMNS = """
            task_id, tenant_id, principal_id, workspace_id, title, description,
            instructions, relative_path, created_at, updated_at, archived_at, node_id, project_dir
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
                        task_id, tenant_id, principal_id, workspace_id, title,
                        description, instructions, relative_path, created_at, updated_at,
                        archived_at, node_id, project_dir)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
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
    public List<Task> list(String tenantId, String principalId, ArchivedFilter archived) {
        ArchivedFilter filter = archived == null ? ArchivedFilter.ALL : archived;
        String condition = switch (filter) {
            case HIDE -> " AND archived_at IS NULL";
            case ONLY -> " AND archived_at IS NOT NULL";
            case ALL -> "";
        };
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM tasks
                    WHERE tenant_id = ? AND principal_id = ?""" + condition + """

                    ORDER BY updated_at DESC, task_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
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
    public List<Task> listByNode(String tenantId, String principalId, String nodeId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM tasks
                    WHERE tenant_id = ? AND principal_id = ? AND node_id = ?
                    ORDER BY created_at, task_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                statement.setString(3, nodeId);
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
                        title = ?, description = ?, instructions = ?,
                        relative_path = ?, updated_at = ?, archived_at = ?, node_id = ?,
                        project_dir = ?
                    WHERE task_id = ?
                    """)) {
                statement.setString(1, task.title());
                statement.setString(2, task.description());
                statement.setString(3, task.instructions());
                statement.setString(4, task.relativePath());
                statement.setTimestamp(5, Timestamp.from(task.updatedAt()));
                statement.setTimestamp(6, task.archivedAt() == null
                        ? null : Timestamp.from(task.archivedAt()));
                statement.setString(7, task.nodeId());
                statement.setString(8, task.projectDir());
                statement.setString(9, task.taskId());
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
        statement.setString(6, task.description());
        statement.setString(7, task.instructions());
        statement.setString(8, task.relativePath());
        statement.setTimestamp(9, Timestamp.from(task.createdAt()));
        statement.setTimestamp(10, Timestamp.from(task.updatedAt()));
        statement.setTimestamp(11, task.archivedAt() == null
                ? null : Timestamp.from(task.archivedAt()));
        statement.setString(12, task.nodeId());
        statement.setString(13, task.projectDir());
    }

    private static Task map(ResultSet rows) throws SQLException {
        Timestamp archived = rows.getTimestamp("archived_at");
        return new Task(
                rows.getString("task_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("workspace_id"),
                rows.getString("title"),
                rows.getString("description"),
                rows.getString("instructions"),
                rows.getString("relative_path"),
                rows.getTimestamp("created_at").toInstant(),
                rows.getTimestamp("updated_at").toInstant(),
                archived == null ? null : archived.toInstant(),
                rows.getString("node_id"),
                rows.getString("project_dir"));
    }
}
