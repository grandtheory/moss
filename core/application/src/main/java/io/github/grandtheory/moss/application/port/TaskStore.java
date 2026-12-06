package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TaskStatus;

/** Task 元数据；正文只在 Task 目录与 Session JSONL。 */
public interface TaskStore {

    Task create(Task task);

    Optional<Task> find(String taskId);

    List<Task> list(String tenantId, String principalId, Set<TaskStatus> statuses);

    void update(Task task);
}
