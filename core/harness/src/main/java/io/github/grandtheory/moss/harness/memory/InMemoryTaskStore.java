package io.github.grandtheory.moss.harness.memory;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Task;

/** 契约测试与无数据库模式用的 Task 表。 */
public final class InMemoryTaskStore implements TaskStore {

    private final Map<String, Task> tasks = new ConcurrentHashMap<>();

    @Override
    public Task create(Task task) {
        Task existing = tasks.putIfAbsent(task.taskId(), task);
        if (existing != null) {
            throw new IllegalStateException("Task 已存在: " + task.taskId());
        }
        return task;
    }

    @Override
    public Optional<Task> find(String taskId) {
        return Optional.ofNullable(tasks.get(taskId));
    }

    @Override
    public List<Task> list(String tenantId, String principalId, ArchivedFilter archived) {
        ArchivedFilter filter = archived == null ? ArchivedFilter.ALL : archived;
        return tasks.values().stream()
                .filter(task -> task.tenantId().equals(tenantId))
                .filter(task -> task.principalId().equals(principalId))
                .filter(task -> switch (filter) {
                    case HIDE -> !task.archived();
                    case ONLY -> task.archived();
                    case ALL -> true;
                })
                .sorted(Comparator.comparing(Task::updatedAt).reversed())
                .toList();
    }

    @Override
    public List<Task> listByNode(String tenantId, String principalId, String nodeId) {
        return tasks.values().stream()
                .filter(task -> task.tenantId().equals(tenantId))
                .filter(task -> task.principalId().equals(principalId))
                .filter(task -> task.nodeId().equals(nodeId))
                .sorted(Comparator.comparing(Task::createdAt))
                .toList();
    }

    @Override
    public void update(Task task) {
        if (!tasks.containsKey(task.taskId())) {
            throw new IllegalStateException("Task 不存在: " + task.taskId());
        }
        tasks.put(task.taskId(), task);
    }
}
