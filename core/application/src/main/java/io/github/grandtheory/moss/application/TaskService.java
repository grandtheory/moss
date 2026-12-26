package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.TaskFiles;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Workspace;

/** Task 的创建、内容修改与归档；Task 不执行，只归类，没有工作流状态。 */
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
                       String description, String instructions) {
        return createWithId(principal, workspace, ids.next("t_"), title, description, instructions);
    }

    /** 预分配 taskId 的服务器项目创建；确认方案重试时保持同一 id。 */
    public Task createWithId(Principal principal, Workspace workspace, String taskId,
                             String title, String description, String instructions) {
        if (!principal.tenantId().equals(workspace.tenantId())
                || !principal.principalId().equals(workspace.principalId())) {
            throw new IllegalArgumentException("Workspace 不属于该 Principal");
        }
        String resolvedId = taskId == null || taskId.isBlank() ? ids.next("t_") : taskId;
        if (tasks.find(resolvedId).isPresent()) {
            throw new IllegalStateException("Task 已存在: " + resolvedId);
        }
        String relativePath = "tasks/" + resolvedId;
        files.createTaskDirectories(new TaskFiles.TaskLocation(
                principal.tenantId(), principal.principalId(),
                workspace.relativePath(), relativePath, principal.osUid()));
        Instant now = clock.now();
        return tasks.create(new Task(
                resolvedId, principal.tenantId(), principal.principalId(),
                workspace.workspaceId(), title, description, instructions,
                relativePath, now, now, null, Task.DEFAULT_NODE, null));
    }

    /**
     * 创建绑定本地节点的项目；不在服务端创建任务目录。
     * {@code taskId} 为 null 时生成新 id；确认方案执行传入预分配 id 以便幂等重试。
     */
    public Task createLocal(Principal principal, Workspace workspace, String taskId,
                            String title, String description, String instructions,
                            String nodeId, String projectDir) {
        if (!principal.tenantId().equals(workspace.tenantId())
                || !principal.principalId().equals(workspace.principalId())) {
            throw new IllegalArgumentException("Workspace 不属于该 Principal");
        }
        if (nodeId == null || nodeId.isBlank() || Task.DEFAULT_NODE.equals(nodeId)) {
            throw new IllegalArgumentException("本地项目必须绑定非 server 节点");
        }
        String resolvedId = taskId == null || taskId.isBlank() ? ids.next("t_") : taskId;
        if (tasks.find(resolvedId).isPresent()) {
            throw new IllegalStateException("Task 已存在: " + resolvedId);
        }
        String relativePath = "tasks/" + resolvedId;
        Instant now = clock.now();
        return tasks.create(new Task(
                resolvedId, principal.tenantId(), principal.principalId(),
                workspace.workspaceId(), title, description, instructions,
                relativePath, now, now, null, nodeId, projectDir));
    }

    public List<Task> listByNode(String tenantId, String principalId, String nodeId) {
        return tasks.listByNode(tenantId, principalId, nodeId);
    }

    public Optional<Task> find(String taskId) {
        return tasks.find(taskId);
    }

    public List<Task> list(String tenantId, String principalId, ArchivedFilter archived) {
        return tasks.list(tenantId, principalId, archived);
    }

    public Task update(String taskId, String title, String description,
                       String instructions) {
        Task task = require(taskId);
        if (task.archived()) {
            throw new IllegalStateException("已归档 Task 不能修改");
        }
        Task updated = new Task(task.taskId(), task.tenantId(), task.principalId(),
                task.workspaceId(), title, description, instructions,
                task.relativePath(), task.createdAt(), clock.now(), task.archivedAt(),
                task.nodeId(), task.projectDir());
        tasks.update(updated);
        return updated;
    }

    public Task setArchived(String taskId, boolean archived) {
        Task task = require(taskId);
        if (task.archived() == archived) {
            return task;
        }
        Instant now = clock.now();
        Task updated = new Task(task.taskId(), task.tenantId(), task.principalId(),
                task.workspaceId(), task.title(), task.description(),
                task.instructions(), task.relativePath(), task.createdAt(), now,
                archived ? now : null, task.nodeId(), task.projectDir());
        tasks.update(updated);
        return updated;
    }

    public Task archive(String taskId) {
        return setArchived(taskId, true);
    }

    public Task unarchive(String taskId) {
        return setArchived(taskId, false);
    }

    private Task require(String taskId) {
        return tasks.find(taskId)
                .orElseThrow(() -> new IllegalStateException("Task 不存在: " + taskId));
    }
}
