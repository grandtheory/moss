package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 任务：产品层文件夹，不是执行单元。
 *
 * <p>一个 Task 对应 Principal Workspace 下的 {@code tasks/<task-id>/}；
 * 真正的执行发生在它下面挂的 Session 里。
 */
public record Task(
        String taskId,
        String tenantId,
        String principalId,
        String workspaceId,
        String title,
        String goal,
        String acceptance,
        TaskStatus status,
        String relativePath,
        Instant createdAt,
        Instant updatedAt,
        Instant archivedAt) {

    public Task {
        DomainChecks.requireId(taskId, "taskId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requireText(title, "title");
        DomainChecks.requirePresent(status, "status");
        DomainChecks.requireText(relativePath, "relativePath");
        DomainChecks.requirePresent(createdAt, "createdAt");
        DomainChecks.requirePresent(updatedAt, "updatedAt");
        if (status == TaskStatus.ARCHIVED && archivedAt == null) {
            throw new IllegalArgumentException("ARCHIVED Task 必须有 archivedAt");
        }
        if (status != TaskStatus.ARCHIVED && archivedAt != null) {
            throw new IllegalArgumentException("只有 ARCHIVED Task 才能有 archivedAt");
        }
    }

    public Task transitionTo(TaskStatus next, Instant at) {
        if (!status.canTransitionTo(next)) {
            throw new IllegalStateException("非法 Task 状态迁移: " + status + " -> " + next);
        }
        Instant archived = next == TaskStatus.ARCHIVED ? at : null;
        return new Task(taskId, tenantId, principalId, workspaceId, title, goal, acceptance,
                next, relativePath, createdAt, at, archived);
    }
}
