package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.TaskFiles;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.TaskStatus;
import io.github.grandtheory.moss.domain.Workspace;

/** Task 的创建、内容修改与状态迁移；Task 不执行，只归类。 */
public final class TaskService {

    private final TaskStore tasks;
    private final TaskFiles files;
    private final IdGenerator ids;
    private final Clock clock;

    public TaskService(TaskStore tasks, TaskFiles files, IdGenerator ids, Clock clock) {
        this.tasks = tasks;
        this.files = files;
        this.ids = ids;
        this.clock = clock;
    }

    public Task create(Principal principal, Workspace workspace, String title,
                       String goal, String acceptance) {
        if (!principal.tenantId().equals(workspace.tenantId())
                || !principal.principalId().equals(workspace.principalId())) {
            throw new IllegalArgumentException("Workspace 不属于该 Principal");
        }
        String taskId = ids.next("t_");
        String relativePath = "tasks/" + taskId;
        files.createTaskDirectories(new TaskFiles.TaskLocation(
                principal.tenantId(), principal.principalId(),
                workspace.relativePath(), relativePath, principal.osUid()));
        Instant now = clock.now();
        return tasks.create(new Task(
                taskId, principal.tenantId(), principal.principalId(),
                workspace.workspaceId(), title, goal, acceptance,
                TaskStatus.INBOX, relativePath, now, now, null));
    }

    public Optional<Task> find(String taskId) {
        return tasks.find(taskId);
    }

    public List<Task> list(String tenantId, String principalId, Set<TaskStatus> statuses) {
        return tasks.list(tenantId, principalId, statuses);
    }

    public Task update(String taskId, String title, String goal, String acceptance) {
        Task task = require(taskId);
        if (task.status() == TaskStatus.ARCHIVED) {
            throw new IllegalStateException("已归档 Task 不能修改");
        }
        Task updated = new Task(task.taskId(), task.tenantId(), task.principalId(),
                task.workspaceId(), title, goal, acceptance, task.status(),
                task.relativePath(), task.createdAt(), clock.now(), task.archivedAt());
        tasks.update(updated);
        return updated;
    }

    public Task transition(String taskId, TaskStatus next) {
        Task task = require(taskId);
        Task updated = task.transitionTo(next, clock.now());
        tasks.update(updated);
        return updated;
    }

    public Task markActive(String taskId) {
        return transition(taskId, TaskStatus.ACTIVE);
    }

    public Task markWaiting(String taskId) {
        return transition(taskId, TaskStatus.WAITING);
    }

    public Task markDone(String taskId) {
        return transition(taskId, TaskStatus.DONE);
    }

    public Task archive(String taskId) {
        return transition(taskId, TaskStatus.ARCHIVED);
    }

    private Task require(String taskId) {
        return tasks.find(taskId)
                .orElseThrow(() -> new IllegalStateException("Task 不存在: " + taskId));
    }
}
