package io.github.grandtheory.moss.adapter.worker;

import java.time.Instant;
import java.util.function.Function;

import io.github.grandtheory.moss.application.AssignmentService;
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

/** 内置服务器 Host 实现：存储由服务端工作区管理；报告由常驻 Host 直接唤醒主会话。 */
public final class ServerHostWorkerFlow extends WorkerFlow {

    public ServerHostWorkerFlow(SessionService sessions, TaskStore tasks,
                                AssignmentService assignments, WorkbenchEventService events,
                                WebTurnStore webTurns, Clock clock) {
        this(sessions, (Function<String, java.util.Optional<Task>>) tasks::find,
                assignments, events, webTurns, clock);
    }

    public ServerHostWorkerFlow(SessionService sessions,
                                Function<String, java.util.Optional<Task>> taskLookup,
                                AssignmentService assignments, WorkbenchEventService events,
                                WebTurnStore webTurns, Clock clock) {
        super(sessions, taskLookup, assignments, events, webTurns, clock);
    }

    @Override
    protected void prepareWorkerStorage(SessionScope scope, Task task, String sessionId) {
        // 服务器会话工作区由 WorkspaceRegistry/DSH Host 管理，不在控制面预置目录。
    }

    @Override
    protected void notifyReportReady(Assignment assignment, AssignmentReport report,
                                     Session target) {
        // 服务器 Host 常驻并直接唤醒主会话；不经过本地节点持久队列。
    }
}
