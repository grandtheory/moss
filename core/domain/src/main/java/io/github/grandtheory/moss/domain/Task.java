package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 任务：产品层文件夹，不是执行单元，也没有工作流状态。
 *
 * <p>一个 Task 对应 Principal Workspace 下的 {@code tasks/<task-id>/}；
 * 真正的执行发生在它下面挂的 Session 里。归档是用户可逆的隐藏标记。
 */
public record Task(
        String taskId,
        String tenantId,
        String principalId,
        String workspaceId,
        String title,
        String description,
        String instructions,
        String relativePath,
        Instant createdAt,
        Instant updatedAt,
        Instant archivedAt,
        String nodeId,
        String projectDir) {

    public static final String DEFAULT_NODE = "server";

    public Task {
        DomainChecks.requireId(taskId, "taskId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(workspaceId, "workspaceId");
        DomainChecks.requireId(nodeId, "nodeId");
        DomainChecks.requireText(title, "title");
        DomainChecks.requireText(relativePath, "relativePath");
        if (DEFAULT_NODE.equals(nodeId)) {
            if (projectDir != null) {
                throw new IllegalArgumentException("server 项目不能有 projectDir");
            }
        } else {
            ProjectDirRules.Validation dir = ProjectDirRules.validateRelative(projectDir);
            if (!dir.valid()) {
                throw new IllegalArgumentException("本地项目需要合法的相对 projectDir: " + dir.code());
            }
            projectDir = dir.normalized();
        }
        if (description != null
                && description.codePointCount(0, description.length())
                > PromptPreferences.MAX_PROMPT_LENGTH) {
            throw new IllegalArgumentException(
                    "description 最多 " + PromptPreferences.MAX_PROMPT_LENGTH + " 字符");
        }
        if (instructions != null
                && instructions.codePointCount(0, instructions.length())
                > PromptPreferences.MAX_PROMPT_LENGTH) {
            throw new IllegalArgumentException(
                    "instructions 最多 " + PromptPreferences.MAX_PROMPT_LENGTH + " 字符");
        }
        DomainChecks.requirePresent(createdAt, "createdAt");
        DomainChecks.requirePresent(updatedAt, "updatedAt");
    }

    public boolean archived() {
        return archivedAt != null;
    }

    /** 兼容 v37 的 12 参调用：本地节点无 projectDir 时由 v38 新调用显式传入。 */
    public Task(String taskId, String tenantId, String principalId, String workspaceId,
                String title, String description, String instructions, String relativePath,
                Instant createdAt, Instant updatedAt, Instant archivedAt, String nodeId) {
        this(taskId, tenantId, principalId, workspaceId, title, description, instructions,
                relativePath, createdAt, updatedAt, archivedAt, nodeId, null);
    }

    /** 兼容 v37 之前的 11 参调用：默认绑定内置 server 节点。 */
    public Task(String taskId, String tenantId, String principalId, String workspaceId,
                String title, String description, String instructions, String relativePath,
                Instant createdAt, Instant updatedAt, Instant archivedAt) {
        this(taskId, tenantId, principalId, workspaceId, title, description, instructions,
                relativePath, createdAt, updatedAt, archivedAt, DEFAULT_NODE, null);
    }
}
