package io.github.grandtheory.moss.adapter.worker;

import java.time.Instant;
import java.util.function.Function;

import io.github.grandtheory.moss.application.AssignmentService;
import io.github.grandtheory.moss.application.MainWakeupService;
import io.github.grandtheory.moss.application.NodeDirectoryService;
import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.WorkerFlow;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.application.port.WebTurnStore;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.Task;

/** 本地节点实现：创建前预置节点目录，终态报告进入 main_wakeups 队列等待 Host 拉取。 */
public final class LocalNodeWorkerFlow extends WorkerFlow {

    private final NodeDirectoryService directories;
    private final MainWakeupService wakeups;

    public LocalNodeWorkerFlow(SessionService sessions, TaskStore tasks,
                               AssignmentService assignments, WorkbenchEventService events,
                               WebTurnStore webTurns, NodeDirectoryService directories,
                               MainWakeupService wakeups, Clock clock) {
        this(sessions, (Function<String, java.util.Optional<Task>>) tasks::find,
                assignments, events, webTurns, directories, wakeups, clock);
    }

    public LocalNodeWorkerFlow(SessionService sessions,
                               Function<String, java.util.Optional<Task>> taskLookup,
                               AssignmentService assignments, WorkbenchEventService events,
                               WebTurnStore webTurns, NodeDirectoryService directories,
                               MainWakeupService wakeups, Clock clock) {
        super(sessions, taskLookup, assignments, events, webTurns, clock);
        this.directories = directories;
        this.wakeups = wakeups;
    }

    @Override
    protected void prepareWorkerStorage(SessionScope scope, Task task, String sessionId) {
        directories.ensureSession(scope.tenantId(), scope.principalId(), task.nodeId(),
                sessionId, task.taskId(), task.title(), task.projectDir());
    }

    @Override
    protected void notifyReportReady(Assignment assignment, AssignmentReport report,
                                     Session target) {
        if (report.kind().terminal()) {
            wakeups.enqueue(assignment.tenantId(), assignment.principalId(),
                    assignment.dispatcherSessionId(), assignment.assignmentId(),
                    report.reportId());
        }
    }
}
