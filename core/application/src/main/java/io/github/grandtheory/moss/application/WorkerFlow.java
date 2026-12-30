package io.github.grandtheory.moss.application;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import io.github.grandtheory.moss.application.audit.WebTurn;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.WebTurnStore;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventSource;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.Task;

/**
 * Worker 生命周期共享流程（模板方法）：服务器 Host 与本地节点共用同一套
 * Session/Assignment/事件/报告/审计写入，差异只在节点特有钩子。
 *
 * <p>子类只实现节点特有步骤（本地节点目录预置、本地节点唤醒队列入队）；
 * 不允许重写状态机顺序，也不允许各自拼事件 payload。
 */
public abstract class WorkerFlow {

    protected final SessionService sessions;
    protected final Function<String, Optional<Task>> taskLookup;
    protected final AssignmentService assignments;
    protected final WorkbenchEventService events;
    protected final WebTurnStore webTurns;
    protected final Clock clock;

    protected WorkerFlow(SessionService sessions, Function<String, Optional<Task>> taskLookup,
                         AssignmentService assignments, WorkbenchEventService events,
                         WebTurnStore webTurns, Clock clock) {
        this.sessions = sessions;
        this.taskLookup = taskLookup;
        this.assignments = assignments;
        this.events = events;
        this.webTurns = webTurns;
        this.clock = clock == null ? Clock.system() : clock;
    }

    /** 节点特有：本地节点创建前确保节点侧会话目录；服务器实现为空操作。 */
    protected abstract void prepareWorkerStorage(SessionScope scope, Task task, String sessionId);

    /** 节点特有：报告落库后如何通知主会话（本地入队 main_wakeups；服务器由 Host 唤醒）。 */
    protected abstract void notifyReportReady(Assignment assignment, AssignmentReport report,
                                              Session target);

    public record AssignmentCommand(String tenantId, String principalId, String workspaceId,
                                    String actorSessionId, String targetSessionId,
                                    String requestId, AssignmentMode mode, String title,
                                    String briefMessageId, String nodeId,
                                    String basis, String reason, boolean queued,
                                    String messagePreview, String planId, String batchId,
                                    Integer index) {
    }

    public record SessionSession(String sessionId, SessionScope scope, String taskId,
                                 String nodeId) {
        public String tenantId() { return scope.tenantId(); }
        public String principalId() { return scope.principalId(); }
        public String workspaceId() { return scope.workspaceId(); }
        public String agentId() { return scope.agentId(); }
    }

    public record TurnCommand(SessionSession session, String eventId, SessionEventType type,
                              String turn, String reasonKind, String reasonCause,
                              String errorCode, String errorMessage,
                              String lastAssistantMessage, String trigger,
                              String nodeId, String assignmentId, String messageId,
                              SessionEventSource source, Instant occurredAt) {
    }

    public record ReportCommand(String tenantId, String principalId, String assignmentId,
                                String messageId, AssignmentReportKind kind, String summary,
                                String artifactRefs, String sourceSessionId,
                                String sourceTurnId, String status, String reason,
                                String triggerTool, String dispatchRequestId,
                                String reportRequestId, Boolean delivered) {
    }

    /** 统一 Worker 创建：写入 title、节点目录预置、WORKER_CREATED 事件。 */
    public final Session createWorker(SessionScope scope, String sessionId, String taskId,
                                      String parentSessionId, String title, String actor,
                                      String cwd, Instant at) {
        Task task = taskLookup.apply(taskId).orElse(null);
        if (task != null) {
            prepareWorkerStorage(scope, task, sessionId);
        }
        Instant when = at == null ? clock.now() : at;
        Session session = sessions.adoptWorker(scope, sessionId, taskId, parentSessionId,
                title, when);
        String payload = "{\"actor\":" + json(actor == null ? "MAIN" : actor)
                + ",\"taskId\":" + json(taskId)
                + ",\"sessionId\":" + json(sessionId)
                + ",\"nodeId\":" + json(session.nodeId())
                + (cwd != null && !cwd.isBlank() ? ",\"cwd\":" + json(cwd) : "")
                + "}";
        SessionEventSource source = "HUMAN".equals(actor)
                ? SessionEventSource.HUMAN : SessionEventSource.MAIN_ASSIGNMENT;
        events.append(new SessionEvent(0, "evt-worker-created-" + taskId + "-" + sessionId,
                scope.tenantId(), scope.principalId(), taskId, sessionId,
                SessionEventType.WORKER_CREATED, payload, when, null, source, null));
        return session;
    }

    /** 统一 Assignment 创建：续派时写同结构 SESSION_CONTINUED 事件。 */
    public final AssignmentService.CreateResult createAssignment(AssignmentCommand cmd) {
        AssignmentService.CreateResult result = assignments.create(
                cmd.tenantId(), cmd.principalId(), cmd.workspaceId(), cmd.actorSessionId(),
                cmd.targetSessionId(), cmd.requestId(), cmd.mode(), cmd.title(),
                cmd.briefMessageId(), cmd.nodeId());
        if (result.created() && cmd.mode() == AssignmentMode.CONTINUE) {
            Assignment assignment = result.assignment();
            Session target = sessions.find(cmd.targetSessionId()).orElse(null);
            String taskId = target == null ? null : target.taskId();
            String payload = "{\"source\":\"MAIN\""
                    + ",\"actorSessionId\":" + json(cmd.actorSessionId())
                    + ",\"targetTaskId\":" + json(taskId)
                    + ",\"targetSessionId\":" + json(cmd.targetSessionId())
                    + ",\"requestId\":" + json(cmd.requestId())
                    + ",\"assignmentId\":" + json(assignment.assignmentId())
                    + ",\"basis\":" + json(cmd.basis())
                    + ",\"queued\":" + cmd.queued()
                    + ",\"reason\":" + json(cmd.reason())
                    + ",\"messagePreview\":" + json(cmd.messagePreview())
                    + (cmd.planId() == null ? "" : ",\"planId\":" + json(cmd.planId()))
                    + (cmd.batchId() == null ? "" : ",\"batchId\":" + json(cmd.batchId()))
                    + (cmd.index() == null ? "" : ",\"index\":" + cmd.index())
                    + "}";
            events.append(new SessionEvent(0, "evt_dispatch_" + cmd.requestId(),
                    cmd.tenantId(), cmd.principalId(), taskId, cmd.targetSessionId(),
                    SessionEventType.SESSION_CONTINUED, payload, clock.now(),
                    assignment.assignmentId(), SessionEventSource.MAIN_ASSIGNMENT,
                    cmd.briefMessageId()));
        }
        return result;
    }

    /** 统一 turn 投影：同结构 payload + web_turns 审计，服务器与本地节点共用。 */
    public final void recordTurn(TurnCommand cmd) {
        SessionSession info = cmd.session();
        String nodeId = cmd.nodeId() == null || cmd.nodeId().isBlank()
                ? info.nodeId() : cmd.nodeId();
        String payload = turnPayload(cmd.type(), cmd.turn(), nodeId, cmd.reasonKind(),
                cmd.reasonCause(), cmd.errorCode(), cmd.errorMessage(),
                cmd.lastAssistantMessage(), cmd.trigger());
        Instant at = cmd.occurredAt() == null ? clock.now() : cmd.occurredAt();
        events.append(new SessionEvent(0, cmd.eventId(), info.tenantId(), info.principalId(),
                info.taskId(), info.sessionId(), cmd.type(), payload, at, cmd.assignmentId(),
                cmd.source() == null ? SessionEventSource.HUMAN : cmd.source(),
                cmd.messageId()));
        if (webTurns == null) {
            return;
        }
        Long turn = parseTurn(cmd.turn());
        if (turn == null || turn < 1) {
            return;
        }
        String turnId = "t_" + UUID.nameUUIDFromBytes(
                (info.sessionId() + ":" + turn).getBytes(StandardCharsets.UTF_8));
        if (cmd.type() == SessionEventType.TURN_STARTED) {
            webTurns.authorized(new WebTurn(turnId, info.sessionId(),
                    info.tenantId(), info.principalId(), info.workspaceId(), info.agentId(),
                    turn, "AUTHORIZED", at, null));
        } else if (cmd.type() == SessionEventType.TURN_ENDED) {
            String status = cmd.reasonKind() == null || cmd.reasonKind().isBlank()
                    ? "UNKNOWN" : cmd.reasonKind().trim().toUpperCase(Locale.ROOT);
            webTurns.ended(turnId, status, at);
        }
    }

    /** 统一报告落库、SESSION_REPORTED 事件与主会话唤醒入口。 */
    public final AssignmentReport recordReport(ReportCommand cmd) {
        AssignmentReport report = assignments.appendReport(
                cmd.tenantId(), cmd.principalId(), cmd.assignmentId(), cmd.messageId(),
                cmd.kind(), cmd.summary(), cmd.artifactRefs(), cmd.sourceSessionId(),
                cmd.sourceTurnId());
        Assignment assignment = assignments.find(cmd.tenantId(), cmd.principalId(),
                cmd.assignmentId()).orElse(null);
        Session target = sessions.find(cmd.sourceSessionId()).orElse(null);
        String taskId = target == null ? null : target.taskId();
        String turn = cmd.sourceTurnId() == null ? "0" : cmd.sourceTurnId();
        String eventId = normalizeId("evt_report_" + cmd.sourceSessionId() + "_" + turn);
        String status = cmd.status() == null || cmd.status().isBlank()
                ? (cmd.kind() == AssignmentReportKind.READY ? "completed" : "failed")
                : cmd.status();
        String reason = cmd.reason() == null || cmd.reason().isBlank()
                ? (cmd.kind() == AssignmentReportKind.READY ? "completed" : cmd.kind().dbValue())
                : cmd.reason();
        String dispatchRequestId = cmd.dispatchRequestId() == null
                || cmd.dispatchRequestId().isBlank()
                ? (assignment == null ? null : assignment.requestId())
                : cmd.dispatchRequestId();
        String reportRequestId = cmd.reportRequestId() == null
                || cmd.reportRequestId().isBlank()
                ? "main-report-" + cmd.sourceSessionId() + "-" + turn
                : cmd.reportRequestId();
        boolean delivered = Boolean.TRUE.equals(cmd.delivered());
        String payload = "{\"source\":\"CHILD\""
                + ",\"kind\":" + json(cmd.kind().dbValue())
                + ",\"reportId\":" + json(report.reportId())
                + ",\"mainSessionId\":"
                + json(assignment == null ? null : assignment.dispatcherSessionId())
                + ",\"workerSessionId\":" + json(cmd.sourceSessionId())
                + ",\"taskId\":" + json(taskId)
                + ",\"turn\":" + json(cmd.sourceTurnId())
                + ",\"status\":" + json(status)
                + ",\"reason\":" + json(reason)
                + ",\"triggerTool\":" + json(cmd.triggerTool())
                + ",\"dispatchRequestId\":" + json(dispatchRequestId)
                + ",\"assignmentId\":" + json(cmd.assignmentId())
                + ",\"reportRequestId\":" + json(reportRequestId)
                + ",\"reportMessageId\":" + json(cmd.messageId())
                + ",\"reportWritten\":true"
                + ",\"delivered\":" + delivered
                + "}";
        events.append(new SessionEvent(0, eventId, cmd.tenantId(), cmd.principalId(),
                taskId, cmd.sourceSessionId(), SessionEventType.SESSION_REPORTED,
                payload, clock.now(), cmd.assignmentId(),
                SessionEventSource.CHILD_REPORT, cmd.messageId()));
        if (assignment != null && target != null) {
            notifyReportReady(assignment, report, target);
        }
        return report;
    }

    protected static String turnPayload(SessionEventType type, String turn, String nodeId,
                                        String reasonKind, String reasonCause, String errorCode,
                                        String errorMessage, String lastAssistantMessage,
                                        String trigger) {
        if (type == SessionEventType.TURN_STARTED) {
            return "{\"turn\":" + turnJson(turn)
                    + ",\"nodeId\":" + json(nodeId) + "}";
        }
        StringBuilder payload = new StringBuilder();
        payload.append("{\"turn\":").append(turnJson(turn))
                .append(",\"nodeId\":").append(json(nodeId))
                .append(",\"reason\":{\"kind\":")
                .append(json(reasonKind == null || reasonKind.isBlank()
                        ? "completed" : reasonKind));
        if (reasonCause != null && !reasonCause.isBlank()) {
            payload.append(",\"reason\":{\"kind\":").append(json(reasonCause)).append('}');
        }
        if (errorCode != null && !errorCode.isBlank()) {
            payload.append(",\"error\":{\"code\":").append(json(errorCode));
            if (errorMessage != null && !errorMessage.isBlank()) {
                payload.append(",\"message\":").append(json(errorMessage));
            }
            payload.append('}');
        } else if (errorMessage != null && !errorMessage.isBlank()) {
            payload.append(",\"message\":").append(json(errorMessage));
        }
        payload.append('}');
        if (trigger != null && !trigger.isBlank()) {
            payload.append(",\"trigger\":").append(json(trigger));
        }
        if (lastAssistantMessage != null) {
            payload.append(",\"lastAssistantMessage\":").append(json(lastAssistantMessage));
        }
        payload.append('}');
        return payload.toString();
    }

    protected static String json(String value) {
        if (value == null) {
            return "null";
        }
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    private static String turnJson(String turn) {
        if (turn == null) {
            return "null";
        }
        try {
            return String.valueOf(Long.parseLong(turn.trim()));
        } catch (NumberFormatException notNumber) {
            return json(turn);
        }
    }

    private static Long parseTurn(String turn) {
        if (turn == null) {
            return null;
        }
        try {
            return Long.parseLong(turn.trim());
        } catch (NumberFormatException notNumber) {
            return null;
        }
    }

    protected static String normalizeId(String raw) {
        String normalized = raw == null ? "" : raw.trim().replaceAll("[^A-Za-z0-9_.@-]", "_");
        return normalized.isBlank() ? "evt_" + UUID.randomUUID() : normalized;
    }
}
