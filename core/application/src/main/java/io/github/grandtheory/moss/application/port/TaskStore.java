package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Task;

/** Task 元数据；正文只在 Task 目录与 Session JSONL。 */
public interface TaskStore {

    Task create(Task task);

    Optional<Task> find(String taskId);

    List<Task> list(String tenantId, String principalId, ArchivedFilter archived);

    /** 节点下全部任务（含归档），用于 projectDir 占用校验。 */
    List<Task> listByNode(String tenantId, String principalId, String nodeId);

    void update(Task task);
}
