package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AssignmentStage;
import io.github.grandtheory.moss.domain.MainWakeup;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventSource;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Workspace;

/** 本地节点派发、事件/Report 接入、probe 对账与本地会话创建。 */
public final class NodeAssignmentService {

    private static final Logger log = LoggerFactory.getLogger(NodeAssignmentService.class);
    private static final long LEASE_SECONDS = 300;
    private static final int LOCAL_TITLE_MAX_CODE_POINTS = 200;
    private static final int LOCAL_MESSAGE_MAX_CODE_POINTS = 4000;

    private record LocalRuntime(String nodeId, boolean running, boolean pendingInteraction) {
    }

    @FunctionalInterface
    public interface LocalTurnListener {
        void onTurnEnded(Session session, String eventId, String turn, String reasonKind,
                         String errorCode, String errorMessage, String lastAssistantMessage);
    }

    private final AssignmentService assignments;
    private final SessionService sessionService;
    private final SessionStore sessions;
    private final TaskStore tasks;
    private final NodeRegistryService registry;
    private final NodeConnectionPort connections;
    private final NodeDirectoryService directories;
    private final WorkbenchEventService events;
    private final MainWakeupService wakeups;
    private final IdGenerator ids;
    private final Clock clock;
    private final NodePolicy policy;
    private final PortalAuditService audit;
    private final Map<String, CompletableFuture<Map<String, Object>>> acceptedWaiters =
            new ConcurrentHashMap<>();
    private final Map<String, LocalRuntime> localRuntime = new ConcurrentHashMap<>();
    private volatile LocalTurnListener localTurnListener;
    private volatile WorkerFlow workerFlow;

    public NodeAssignmentService(AssignmentService assignments, SessionService sessionService,
                                 SessionStore sessions, TaskStore tasks,
                                 NodeRegistryService registry, NodeConnectionPort connections,
                                 NodeDirectoryService directories, WorkbenchEventService events,
                                 MainWakeupService wakeups, IdGenerator ids, Clock clock,
                                 NodePolicy policy, PortalAuditService audit) {
        this.assignments = assignments;
        this.sessionService = sessionService;
        this.sessions = sessions;
        this.tasks = tasks;
        this.registry = registry;
        this.connections = connections;
        this.directories = directories;
        this.events = events;
        this.wakeups = wakeups;
        this.ids = ids;
        this.clock = clock;
        this.policy = policy == null ? NodePolicy.defaults() : policy;
        this.audit = audit;
    }

    public void setLocalTurnListener(LocalTurnListener listener) {
        this.localTurnListener = listener;
    }

    /** 装配层注入本地节点实现；未注入时退回与本地节点等价的内置流程（测试兼容）。 */
    public void setWorkerFlow(WorkerFlow flow) {
        this.workerFlow = flow;
    }

    private WorkerFlow workerFlow() {
        WorkerFlow current = workerFlow;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (workerFlow == null) {
                workerFlow = new WorkerFlow(sessionService, tasks::find, assignments,
                        events, null, clock) {
                    @Override
                    protected void prepareWorkerStorage(SessionScope scope, Task task,
                                                         String sessionId) {
                        directories.ensureSession(scope.tenantId(), scope.principalId(),
                                task.nodeId(), sessionId, task.taskId(), task.title(),
                                task.projectDir());
                    }

                    @Override
                    protected void notifyReportReady(Assignment assignment,
                                                     AssignmentReport report,
                                                     Session target) {
                        if (report.kind().terminal()) {
                            wakeups.enqueue(assignment.tenantId(), assignment.principalId(),
                                    assignment.dispatcherSessionId(),
                                    assignment.assignmentId(), report.reportId());
                        }
                    }
                };
            }
            return workerFlow;
        }
    }

    public boolean localSessionRunning(String sessionId) {
        LocalRuntime runtime = localRuntime.get(sessionId);
        return runtime != null && runtime.running();
    }

    public boolean localSessionPending(String sessionId) {
        LocalRuntime runtime = localRuntime.get(sessionId);
        return runtime != null && runtime.pendingInteraction();
    }

    /** 节点断开后清除该节点上报的本地会话运行/待处理状态。 */
    public void clearNodeRuntime(String nodeId) {
        if (nodeId == null) {
            return;
        }
        localRuntime.entrySet().removeIf(entry -> nodeId.equals(entry.getValue().nodeId()));
    }

    /** 本地会话重命名：经节点 Bridge 调用 DSH session/rename 并更新 Portal 标题。 */
    public Session renameLocalSession(Session session, String title) {
        if (session == null || Assignment.DEFAULT_NODE.equals(session.nodeId())) {
            throw new NodeException(NodeException.NOT_FOUND, "本地会话不存在");
        }
        String normalized = title == null ? "" : title.trim();
        if (normalized.isEmpty()) {
            throw new NodeException(NodeException.SESSION_TITLE_INVALID, "会话标题不能为空");
        }
        if (normalized.codePointCount(0, normalized.length()) > LOCAL_TITLE_MAX_CODE_POINTS) {
            throw new NodeException(NodeException.SESSION_TITLE_INVALID, "会话标题过长");
        }
        registry.requireUsable(session.scope().tenantId(), session.scope().principalId(),
                session.nodeId());
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "session.rename");
        frame.put("requestId", ids.next("req_"));
        frame.put("nodeId", session.nodeId());
        frame.put("sessionId", session.sessionId());
        frame.put("title", normalized);
        try {
            Map<String, Object> result = connections.request(session.nodeId(), frame,
                    policy.commandTimeout());
            if (Boolean.FALSE.equals(result.get("ok"))) {
                throw new NodeException(text(result, "errorCode") == null
                        ? NodeException.SESSION_TITLE_INVALID : text(result, "errorCode"),
                        text(result, "message") == null ? "会话重命名失败" : text(result, "message"));
            }
            String updated = text(result, "title");
            String nextTitle = updated == null ? normalized : updated;
            Session next = session.withTitle(truncateText(nextTitle, LOCAL_TITLE_MAX_CODE_POINTS));
            sessions.save(next);
            return next;
        } catch (NodeCommandException failure) {
            throw new NodeException(NodeException.UNAVAILABLE,
                    failure.getMessage() == null ? "节点暂时不可用" : failure.getMessage());
        }
    }

    public record LocalDispatchResult(Assignment assignment, AssignmentDelivery delivery,
                                      AssignmentStage stage, boolean accepted,
                                      String nodeError) {
    }

    public record EventResult(boolean ack, String eventId) {
        public static EventResult ignored() {
            return new EventResult(false, null);
        }
    }

    public LocalDispatchResult dispatchLocal(Principal principal, Workspace workspace,
                                             String actorSessionId, String targetSessionId,
                                             String requestId, String messageId,
                                             String modeValue, String title, String brief,
                                             Map<String, Object> envelope,
                                             boolean createSession) {
        return dispatchLocal(principal, workspace, actorSessionId, targetSessionId, requestId,
                messageId, modeValue, title, brief, envelope, createSession,
                null, null, false, null, null, null, null);
    }

    public LocalDispatchResult dispatchLocal(Principal principal, Workspace workspace,
                                             String actorSessionId, String targetSessionId,
                                             String requestId, String messageId,
                                             String modeValue, String title, String brief,
                                             Map<String, Object> envelope,
                                             boolean createSession,
                                             String basis, String reason, boolean queued,
                                             String messagePreview, String planId,
                                             String batchId, Integer index) {
        Session dispatcher = sessions.find(actorSessionId)
                .orElseThrow(() -> new AssignmentException(AssignmentException.SESSION_NOT_FOUND,
                        "dispatcher session 不存在"));
        if (!dispatcher.scope().tenantId().equals(principal.tenantId())
                || !dispatcher.scope().principalId().equals(principal.principalId())
                || !dispatcher.scope().workspaceId().equals(workspace.workspaceId())) {
            throw new AssignmentException(AssignmentException.ACCESS_DENIED, "dispatcher 不属于当前身份");
        }
        if (dispatcher.role() != SessionRole.MAIN) {
            throw new AssignmentException(AssignmentException.ACCESS_DENIED, "只允许 MAIN 派发");
        }
        Session target = sessions.find(targetSessionId)
                .orElseThrow(() -> new AssignmentException(AssignmentException.SESSION_NOT_FOUND,
                        "target session 不存在"));
        if (!target.scope().tenantId().equals(principal.tenantId())
                || !target.scope().principalId().equals(principal.principalId())
                || !target.scope().workspaceId().equals(workspace.workspaceId())) {
            throw new AssignmentException(AssignmentException.ACCESS_DENIED, "目标 Session 不属于当前身份");
        }
        if (target.nodeId() == null || Assignment.DEFAULT_NODE.equals(target.nodeId())) {
            throw new AssignmentException(AssignmentException.INVALID, "目标不是本地节点会话");
        }
        if (target.taskId() == null) {
            throw new AssignmentException(AssignmentException.INVALID, "目标不是项目会话");
        }
        Task task = tasks.find(target.taskId())
                .orElseThrow(() -> new AssignmentException(AssignmentException.INVALID,
                        "目标项目不存在"));
        if (!task.nodeId().equals(target.nodeId())) {
            throw new AssignmentException(AssignmentException.NODE_MISMATCH,
                    "目标项目与会话节点不一致");
        }
        if (brief == null || brief.isBlank()) {
            throw new ConfirmationException(ConfirmationException.BRIEF_REQUIRED,
                    "本次任务不能为空", "brief");
        }
        if (brief.codePointCount(0, brief.length()) > ConfirmationService.BRIEF_MAX_CODE_POINTS) {
            throw new ConfirmationException(ConfirmationException.BRIEF_TOO_LONG,
                    "本次任务最多 4000 字符", "brief");
        }
        registry.requireUsable(principal.tenantId(), principal.principalId(), target.nodeId());
        if (requestId == null || requestId.isBlank() || messageId == null || messageId.isBlank()) {
            throw new AssignmentException(AssignmentException.INVALID, "缺少 requestId 或 messageId");
        }
        AssignmentMode mode;
        try {
            mode = AssignmentMode.fromDb(modeValue == null || modeValue.isBlank()
                    ? "continue" : modeValue);
        } catch (RuntimeException invalid) {
            throw new AssignmentException(AssignmentException.INVALID, "无效的 mode");
        }
        AssignmentService.CreateResult created = workerFlow().createAssignment(
                new WorkerFlow.AssignmentCommand(
                        principal.tenantId(), principal.principalId(), workspace.workspaceId(),
                        actorSessionId, targetSessionId, requestId, mode,
                        title == null || title.isBlank() ? task.title() : title.trim(),
                        messageId, target.nodeId(), basis, reason, queued,
                        messagePreview, planId, batchId, index));
        Assignment assignment = created.assignment();
        Map<String, Object> normalizedEnvelope = normalizeEnvelope(envelope, assignment,
                brief.trim(), actorSessionId, targetSessionId);
        List<AssignmentDelivery> existingDeliveries = assignments.deliveries(assignment.assignmentId());
        AssignmentDelivery delivery = existingDeliveries.isEmpty() ? null : existingDeliveries.get(0);
        if (!created.created() && delivery != null
                && (delivery.ackedAt() != null || delivery.failedAt() != null)) {
            return new LocalDispatchResult(assignment, delivery,
                    assignments.stage(assignment, clock.now()),
                    delivery.ackedAt() != null, delivery.failureCode());
        }
        if (delivery == null || delivery.dispatchedAt() == null) {
            delivery = assignments.markDispatched(principal.tenantId(), principal.principalId(),
                    assignment.assignmentId(), target.nodeId(), clock.now().plusSeconds(LEASE_SECONDS));
        }
        String commandId = "cmd_" + assignment.assignmentId() + "_1";
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "assignment.dispatch");
        frame.put("protocol", "moss.node.v1");
        frame.put("commandId", commandId);
        frame.put("assignmentId", assignment.assignmentId());
        frame.put("requestId", requestId);
        frame.put("messageId", messageId);
        frame.put("leaseId", delivery.leaseId());
        frame.put("nodeId", target.nodeId());
        frame.put("sessionId", targetSessionId);
        frame.put("createSession", createSession);
        frame.put("projectId", task.taskId());
        frame.put("projectTitle", task.title());
        frame.put("projectDir", task.projectDir());
        frame.put("envelope", normalizedEnvelope);
        frame.put("createdAt", clock.now().toString());
        CompletableFuture<Map<String, Object>> waiter = new CompletableFuture<>();
        acceptedWaiters.put(waiterKey(target.nodeId(), assignment.assignmentId()), waiter);
        try {
            connections.send(target.nodeId(), frame);
            Map<String, Object> accepted = waiter.get(policy.commandTimeout().toMillis(),
                    TimeUnit.MILLISECONDS);
            delivery = assignments.markAcked(principal.tenantId(), principal.principalId(),
                    assignment.assignmentId());
            record(principal.tenantId(), principal.principalId(), target.nodeId(),
                    PortalEventType.NODE_DISPATCH_ACCEPTED,
                    "{\"assignmentId\":\"" + assignment.assignmentId() + "\"}");
            return new LocalDispatchResult(assignment, delivery,
                    assignments.stage(assignment, clock.now()), true,
                    text(accepted, "code"));
        } catch (TimeoutException timeout) {
            return new LocalDispatchResult(assignment, delivery,
                    assignments.stage(assignment, clock.now()), false, "E_NODE_TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return new LocalDispatchResult(assignment, delivery,
                    assignments.stage(assignment, clock.now()), false, "E_NODE_TIMEOUT");
        } catch (ExecutionException failed) {
            Throwable cause = failed.getCause();
            String code = cause instanceof NodeCommandException node
                    ? node.code() : "E_NODE_DISPATCH_FAILED";
            String message = cause == null ? code : cause.getMessage();
            try {
                assignments.markFailed(principal.tenantId(), principal.principalId(),
                        assignment.assignmentId(), code);
            } catch (RuntimeException ignored) {
            }
            record(principal.tenantId(), principal.principalId(), target.nodeId(),
                    PortalEventType.NODE_DISPATCH_DENIED,
                    "{\"assignmentId\":\"" + assignment.assignmentId()
                            + "\",\"code\":\"" + safe(code) + "\"}");
            throw new AssignmentException(
                    code != null && code.startsWith("E_") ? code : AssignmentException.INVALID,
                    message == null ? "节点拒绝派发" : message);
        } catch (NodeCommandException offline) {
            try {
                assignments.markFailed(principal.tenantId(), principal.principalId(),
                        assignment.assignmentId(), offline.code());
            } catch (RuntimeException ignored) {
            }
            record(principal.tenantId(), principal.principalId(), target.nodeId(),
                    PortalEventType.NODE_DISPATCH_DENIED,
                    "{\"assignmentId\":\"" + assignment.assignmentId()
                            + "\",\"code\":\"" + safe(offline.code()) + "\"}");
            throw new AssignmentException(AssignmentException.NODE_UNAVAILABLE,
                    offline.getMessage() == null ? "节点离线，暂时无法派发" : offline.getMessage());
        } catch (RuntimeException failure) {
            throw failure;
        } finally {
            acceptedWaiters.remove(WAITER_PREFIX + waiterKey(target.nodeId(),
                    assignment.assignmentId()));
        }
    }

    private static final String WAITER_PREFIX = "";

    private static String waiterKey(String nodeId, String assignmentId) {
        return WAITER_PREFIX + nodeId + "\u0000" + assignmentId;
    }

    private Map<String, Object> normalizeEnvelope(Map<String, Object> provided,
                                                  Assignment assignment, String brief,
                                                  String fromSessionId, String toSessionId) {
        Map<String, Object> envelope = new LinkedHashMap<>();
        List<Map<String, Object>> parts = new ArrayList<>();
        String textValue = brief;
        if (provided != null) {
            Object schema = provided.get("schema");
            Object kind = provided.get("kind");
            if (schema != null && !"moss.agent.v1".equals(schema)) {
                throw new AssignmentException(AssignmentException.INVALID, "Envelope schema 不支持");
            }
            if (kind != null && !"ASSIGNMENT".equals(kind)) {
                throw new AssignmentException(AssignmentException.INVALID, "Envelope kind 必须是 ASSIGNMENT");
            }
            if (provided.get("parts") instanceof List<?> rawParts) {
                for (Object part : rawParts) {
                    if (part instanceof Map<?, ?> map && "text".equals(map.get("type"))
                            && map.get("text") != null) {
                        parts.add(Map.of("type", "text", "text", map.get("text").toString()));
                    }
                }
            }
            if (!parts.isEmpty()) {
                StringBuilder combined = new StringBuilder();
                for (Map<String, Object> part : parts) {
                    if (combined.length() > 0) {
                        combined.append('\n');
                    }
                    combined.append(part.get("text"));
                }
                textValue = combined.toString();
            }
            if (provided.get("artifacts") instanceof List<?> artifacts) {
                envelope.put("artifacts", artifacts);
            }
        }
        if (parts.isEmpty()) {
            parts.add(Map.of("type", "text", "text", textValue));
        }
        envelope.put("schema", "moss.agent.v1");
        envelope.put("messageId", assignment.briefMessageId());
        envelope.put("kind", "ASSIGNMENT");
        envelope.put("parts", parts);
        if (!envelope.containsKey("artifacts")) {
            envelope.put("artifacts", List.of());
        }
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("assignmentId", assignment.assignmentId());
        metadata.put("requestId", assignment.requestId());
        metadata.put("messageId", assignment.briefMessageId());
        metadata.put("fromSessionId", fromSessionId);
        metadata.put("toSessionId", toSessionId);
        metadata.put("nodeId", assignment.nodeId());
        metadata.put("source", "MAIN_ASSIGNMENT");
        envelope.put("metadata", metadata);
        return envelope;
    }

    /** Gateway 收到 assignment.accepted/rejected 时先调用；返回是否已唤醒等待者。 */
    public boolean onAccepted(String nodeId, Map<String, Object> frame) {
        String assignmentId = text(frame, "assignmentId");
        String key = waiterKey(nodeId, assignmentId);
        CompletableFuture<Map<String, Object>> waiter = acceptedWaiters.remove(key);
        if (waiter != null) {
            waiter.complete(frame);
            return true;
        }
        Assignment assignment = assignments.find(byTenant(frame), byPrincipal(frame),
                assignmentId).orElse(null);
        if (assignment == null || !assignment.nodeId().equals(nodeId)) {
            return false;
        }
        try {
            assignments.markAcked(assignment.tenantId(), assignment.principalId(),
                    assignment.assignmentId());
        } catch (RuntimeException ignored) {
        }
        return false;
    }

    public boolean onRejected(String nodeId, Map<String, Object> frame) {
        String assignmentId = text(frame, "assignmentId");
        String code = frame.get("code") == null ? "E_NODE_DISPATCH_REJECTED"
                : frame.get("code").toString();
        String message = frame.get("message") == null ? code : frame.get("message").toString();
        String key = waiterKey(nodeId, assignmentId);
        CompletableFuture<Map<String, Object>> waiter = acceptedWaiters.remove(key);
        if (waiter != null) {
            waiter.completeExceptionally(new NodeCommandException(code, message));
            return true;
        }
        assignments.find(byTenant(frame), byPrincipal(frame), assignmentId).ifPresent(a -> {
            if (a.nodeId().equals(nodeId)) {
                try {
                    assignments.markFailed(a.tenantId(), a.principalId(), a.assignmentId(), code);
                } catch (RuntimeException ignored) {
                }
            }
        });
        return false;
    }

    private String byTenant(Map<String, Object> frame) {
        // 回调帧不带 tenant；从 assignment 查找需要 tenant，通过 NodeAssignmentService
        // 只能由 Control/Gateway 传入带 tenant 的上下文；此处由 Gateway 先补入。
        Object value = frame.get("tenantId");
        return value == null ? "" : value.toString();
    }

    private String byPrincipal(Map<String, Object> frame) {
        Object value = frame.get("principalId");
        return value == null ? "" : value.toString();
    }

    /** Gateway 调用：处理节点 outbox 事件并返回是否可 event.ack。 */
    public EventResult handleEvent(String nodeId, Map<String, Object> frame) {
        String type = frame.get("type") == null ? "" : frame.get("type").toString();
        String assignmentId = text(frame, "assignmentId");
        String eventId = text(frame, "eventId");
        switch (type) {
            case "assignment.accepted" -> {
                onAccepted(nodeId, frame);
                return new EventResult(false, null);
            }
            case "assignment.rejected" -> {
                onRejected(nodeId, frame);
                return new EventResult(false, null);
            }
            case "assignment.started" -> {
                return eventId == null ? EventResult.ignored() : new EventResult(true, eventId);
            }
            case "turn.event" -> {
                return handleTurnEvent(nodeId, frame, assignmentId, eventId);
            }
            case "assignment.report" -> {
                return handleReport(nodeId, frame, assignmentId, eventId);
            }
            case "probe.result" -> {
                handleProbe(nodeId, frame);
                return EventResult.ignored();
            }
            case "session.meta" -> {
                return handleSessionMeta(nodeId, frame, eventId);
            }
            case "session.turn" -> {
                return handleSessionTurn(nodeId, frame, eventId);
            }
            default -> {
                return EventResult.ignored();
            }
        }
    }

    private EventResult handleSessionMeta(String nodeId, Map<String, Object> frame,
                                          String eventId) {
        if (eventId == null) {
            return EventResult.ignored();
        }
        String sessionId = text(frame, "sessionId");
        Session session = localSessionForNode(nodeId, frame, sessionId);
        if (session == null) {
            return EventResult.ignored();
        }
        Instant at = parseInstant(frame.get("lastActiveAt"));
        Session next = session;
        Object rawTitle = frame.get("title");
        // 会话显示名统一为 title：创建时写入的 label 是权威初始标题，
        // DSH 自动生成标题只用于补齐没有标题的旧会话；人工重命名走显式 rename。
        if (session.title() == null && rawTitle instanceof String raw && !raw.isBlank()) {
            String title = truncateText(raw.trim(), LOCAL_TITLE_MAX_CODE_POINTS);
            if (!title.equals(session.title())) {
                next = next.withTitle(title);
            }
        }
        if (at != null && at.isAfter(next.lastActiveAt())) {
            next = next.withLastActiveAt(at);
        }
        if (!next.equals(session)) {
            sessions.save(next);
        }
        Boolean running = booleanValue(frame.get("running"));
        Boolean pending = booleanValue(frame.get("pendingInteraction"));
        updateRuntime(nodeId, sessionId, running, pending);
        return new EventResult(true, eventId);
    }

    private EventResult handleSessionTurn(String nodeId, Map<String, Object> frame,
                                          String eventId) {
        if (eventId == null) {
            return EventResult.ignored();
        }
        String sessionId = text(frame, "sessionId");
        Session session = localSessionForNode(nodeId, frame, sessionId);
        if (session == null) {
            return EventResult.ignored();
        }
        String phase = text(frame, "phase");
        if (!"start".equals(phase) && !"end".equals(phase)) {
            return EventResult.ignored();
        }
        boolean end = "end".equals(phase);
        Instant at = parseInstant(frame.get("time"));
        if (at == null) {
            at = clock.now();
        }
        if (at.isAfter(session.lastActiveAt())) {
            session = session.withLastActiveAt(at);
            sessions.save(session);
        }
        updateRuntime(nodeId, sessionId, !end, end ? Boolean.FALSE : null);
        String turnValue = text(frame, "turn");
        if (turnValue == null) {
            turnValue = "1";
        }
        String reasonKind = end ? text(frame, "reasonKind") : null;
        if (end && reasonKind == null) {
            reasonKind = "completed";
        }
        String errorCode = text(frame, "errorCode");
        String errorMessage = text(frame, "errorMessage");
        if (errorMessage != null) {
            errorMessage = truncateText(errorMessage, LOCAL_MESSAGE_MAX_CODE_POINTS);
        }
        String summary = text(frame, "summary");
        if (summary != null) {
            summary = truncateText(summary, LOCAL_MESSAGE_MAX_CODE_POINTS);
        }
        String sessionEventId = "evt_node_" + nodeId + "_" + eventId;
        workerFlow().recordTurn(new WorkerFlow.TurnCommand(
                new WorkerFlow.SessionSession(session.sessionId(), session.scope(),
                        session.taskId(), session.nodeId()),
                sessionEventId,
                end ? SessionEventType.TURN_ENDED : SessionEventType.TURN_STARTED,
                turnValue, reasonKind, null, errorCode, errorMessage, summary, null,
                nodeId, null, null, SessionEventSource.HUMAN, at));
        if (end) {
            Session current = session;
            LocalTurnListener listener = localTurnListener;
            if (listener != null) {
                try {
                    listener.onTurnEnded(current, sessionEventId, turnValue == null ? "1" : turnValue,
                            text(frame, "reasonKind") == null ? "completed" : text(frame, "reasonKind"),
                            text(frame, "errorCode"), text(frame, "errorMessage"),
                            text(frame, "summary"));
                } catch (RuntimeException failure) {
                    log.warn("local turn outcome listener failed session={}: {}",
                            sessionId, failure.getMessage());
                }
            }
        }
        return new EventResult(true, eventId);
    }

    private Session localSessionForNode(String nodeId, Map<String, Object> frame,
                                        String sessionId) {
        if (sessionId == null || nodeId == null) {
            return null;
        }
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null || Assignment.DEFAULT_NODE.equals(session.nodeId())
                || !nodeId.equals(session.nodeId())) {
            return null;
        }
        String tenantId = text(frame, "tenantId");
        String principalId = text(frame, "principalId");
        if (tenantId != null && !tenantId.equals(session.scope().tenantId())) {
            return null;
        }
        if (principalId != null && !principalId.equals(session.scope().principalId())) {
            return null;
        }
        return session;
    }

    private void updateRuntime(String nodeId, String sessionId, Boolean running,
                               Boolean pendingInteraction) {
        localRuntime.compute(sessionId, (id, current) -> {
            boolean nextRunning = running != null ? running : current != null && current.running();
            boolean nextPending = pendingInteraction != null
                    ? pendingInteraction : current != null && current.pendingInteraction();
            return new LocalRuntime(nodeId, nextRunning, nextPending);
        });
    }

    private static Boolean booleanValue(Object value) {
        return value instanceof Boolean bool ? bool : null;
    }

    private static Instant parseInstant(Object value) {
        if (value instanceof Number number) {
            long millis = number.longValue();
            return millis > 0 ? Instant.ofEpochMilli(millis) : null;
        }
        if (value instanceof String raw && !raw.isBlank()) {
            try {
                return Instant.parse(raw.trim());
            } catch (DateTimeParseException invalid) {
                return null;
            }
        }
        return null;
    }

    private static String truncateText(String value, int maxCodePoints) {
        if (value == null || value.codePointCount(0, value.length()) <= maxCodePoints) {
            return value;
        }
        int end = value.offsetByCodePoints(0, maxCodePoints - 1);
        return value.substring(0, end) + "…";
    }

    private EventResult handleTurnEvent(String nodeId, Map<String, Object> frame,
                                        String assignmentId, String eventId) {
        if (assignmentId == null || eventId == null) {
            return EventResult.ignored();
        }
        Assignment assignment = requireAssignmentForNode(nodeId, frame, assignmentId);
        if (assignment == null) {
            return EventResult.ignored();
        }
        Session target = sessions.find(assignment.targetSessionId()).orElse(null);
        if (target == null) {
            return EventResult.ignored();
        }
        Map<?, ?> event = frame.get("event") instanceof Map<?, ?> map ? map : Map.of();
        String eventType = event.get("type") == null ? "" : event.get("type").toString();
        SessionEventType type = switch (eventType) {
            case "turn/start" -> SessionEventType.TURN_STARTED;
            case "turn/end" -> SessionEventType.TURN_ENDED;
            default -> null;
        };
        if (type == null) {
            return new EventResult(true, eventId);
        }
        Object rawReason = event.get("reasonKind");
        String reasonKind = rawReason == null ? null : rawReason.toString();
        if (reasonKind != null && (reasonKind.isBlank() || "null".equals(reasonKind))) {
            reasonKind = null;
        }
        String turnValue = String.valueOf(event.get("turn"));
        String errorCode = scalarText(event.get("errorCode"));
        String errorMessage = scalarText(event.get("errorMessage"));
        String lastAssistantMessage = scalarText(event.get("lastAssistantMessage"));
        String trigger = scalarText(event.get("trigger"));
        workerFlow().recordTurn(new WorkerFlow.TurnCommand(
                new WorkerFlow.SessionSession(target.sessionId(), target.scope(),
                        target.taskId(), target.nodeId()),
                "evt_node_" + nodeId + "_" + eventId, type, turnValue,
                type == SessionEventType.TURN_ENDED ? reasonKind : null,
                scalarText(event.get("reasonCause")),
                errorCode, errorMessage, lastAssistantMessage, trigger,
                nodeId, assignment.assignmentId(), assignment.briefMessageId(),
                SessionEventSource.MAIN_ASSIGNMENT, clock.now()));
        return new EventResult(true, eventId);
    }

    private EventResult handleReport(String nodeId, Map<String, Object> frame,
                                     String assignmentId, String eventId) {
        if (assignmentId == null || eventId == null) {
            return EventResult.ignored();
        }
        Assignment assignment = requireAssignmentForNode(nodeId, frame, assignmentId);
        if (assignment == null) {
            return EventResult.ignored();
        }
        String kindWire = text(frame, "kind");
        AssignmentReportKind kind;
        try {
            kind = AssignmentReportKind.fromDb(kindWire == null ? "failed" : kindWire);
        } catch (RuntimeException invalid) {
            return EventResult.ignored();
        }
        String summary = text(frame, "summary");
        if (summary == null || summary.isBlank()) {
            summary = "[无摘要]";
        }
        String reportMessageId = text(frame, "reportMessageId");
        if (reportMessageId == null) {
            reportMessageId = "msgrep_" + eventId;
        }
        String artifacts = jsonArray(frame.get("artifactRefs"));
        Object rawTurn = frame.get("turn");
        String turn = null;
        if (rawTurn != null) {
            String normalized = rawTurn.toString().trim().replaceAll("[^A-Za-z0-9_.@-]", "_");
            if (!normalized.isBlank()) {
                turn = normalized;
            }
        }
        try {
            Boolean delivered = frame.get("delivered") instanceof Boolean flag ? flag : null;
            workerFlow().recordReport(new WorkerFlow.ReportCommand(
                    assignment.tenantId(), assignment.principalId(), assignmentId,
                    reportMessageId, kind, summary, artifacts,
                    assignment.targetSessionId(), turn,
                    text(frame, "status"), text(frame, "reason"),
                    text(frame, "triggerTool"), text(frame, "requestId"),
                    text(frame, "reportRequestId"), delivered));
        } catch (RuntimeException invalid) {
            log.warn("local assignment report ignored assignment={} kind={}: {}",
                    assignmentId, kind.dbValue(), invalid.getMessage());
            return EventResult.ignored();
        }
        return new EventResult(true, eventId);
    }

    /** 重连后由 Portal 发起的对账 probe；只包含仍未 ack/未失败/未对账的本地 delivery。 */
    public Map<String, Object> probeForNode(String tenantId, String principalId, String nodeId) {
        if (tenantId == null || principalId == null || nodeId == null || nodeId.isBlank()) {
            return null;
        }
        List<Map<String, Object>> entries = new ArrayList<>();
        for (Task task : tasks.listByNode(tenantId, principalId, nodeId)) {
            for (Assignment assignment : assignments.listByTask(tenantId, principalId,
                    task.taskId(), 100)) {
                if (!nodeId.equals(assignment.nodeId())) {
                    continue;
                }
                for (AssignmentDelivery delivery : assignments.deliveries(assignment.assignmentId())) {
                    if (delivery.dispatchedAt() != null && delivery.failedAt() == null
                            && delivery.reconciledAt() == null
                            && delivery.ackedAt() == null) {
                        Map<String, Object> entry = new LinkedHashMap<>();
                        entry.put("assignmentId", assignment.assignmentId());
                        entry.put("requestId", assignment.requestId());
                        entry.put("commandId", "cmd_" + assignment.assignmentId() + "_1");
                        entries.add(entry);
                        break;
                    }
                }
            }
        }
        if (entries.isEmpty()) {
            return null;
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "probe");
        frame.put("probeId", ids.next("pr_"));
        frame.put("nodeId", nodeId);
        frame.put("assignments", entries);
        return frame;
    }

    private void handleProbe(String nodeId, Map<String, Object> frame) {
        Object raw = frame.get("entries");
        if (!(raw instanceof List<?> entries)) {
            return;
        }
        for (Object item : entries) {
            if (!(item instanceof Map<?, ?> map)) {
                continue;
            }
            Object assignmentId = map.get("assignmentId");
            if (assignmentId == null) {
                continue;
            }
            assignments.findById(assignmentId.toString())
                    .ifPresent(a -> {
                        if (a.nodeId().equals(nodeId)) {
                            assignments.reconcileDelivery(a.tenantId(), a.principalId(),
                                    a.assignmentId());
                        }
                    });
        }
    }

    private Assignment requireAssignmentForNode(String nodeId, Map<String, Object> frame,
                                                String assignmentId) {
        String tenantId = byTenant(frame);
        String principalId = byPrincipal(frame);
        if (!tenantId.isEmpty() && !principalId.isEmpty()) {
            Assignment assignment = assignments.find(tenantId, principalId, assignmentId)
                    .orElse(null);
            return assignment != null && assignment.nodeId().equals(nodeId) ? assignment : null;
        }
        LogicalAssignment lookup = lookupByNode(nodeId, assignmentId);
        return lookup == null ? null : lookup.assignment();
    }

    private record LogicalAssignment(Assignment assignment) {
    }

    private LogicalAssignment lookupByNode(String nodeId, String assignmentId) {
        // 回退：从 pending waiter 丢失时无法查 tenant；由 Gateway 注入上下文（见 Control 装配说明）。
        return null;
    }

    public Session createLocalSession(Principal principal, Workspace workspace, String taskId,
                                      String sessionIdHint) {
        return createLocalSession(principal, workspace, taskId, sessionIdHint, null);
    }

    public Session createLocalSession(Principal principal, Workspace workspace, String taskId,
                                      String sessionIdHint, String title) {
        Task task = tasks.find(taskId).orElse(null);
        if (task == null || !task.tenantId().equals(principal.tenantId())
                || !task.principalId().equals(principal.principalId())
                || !task.workspaceId().equals(workspace.workspaceId()) || task.archived()) {
            throw new NodeException(NodeException.NOT_FOUND, "项目不存在或已归档");
        }
        if (Assignment.DEFAULT_NODE.equals(task.nodeId())) {
            throw new NodeException(NodeException.NOT_FOUND, "服务器项目不使用本地会话创建");
        }
        Session main = sessions.findMain(principal.tenantId(), principal.principalId())
                .orElseThrow(() -> new NodeException(NodeException.NOT_FOUND, "主会话不存在"));
        String sessionId = sessionIdHint == null || sessionIdHint.isBlank()
                ? ids.next("s_") : sessionIdHint;
        Session existing = sessions.find(sessionId).orElse(null);
        if (existing != null) {
            if (!existing.taskId().equals(taskId)) {
                throw new NodeException(NodeException.SESSION_NODE_MISMATCH, "会话已存在但属于其他项目");
            }
            return existing;
        }
        registry.requireUsable(principal.tenantId(), principal.principalId(), task.nodeId());
        String normalizedTitle = title == null || title.isBlank() ? null
                : truncateText(title.trim(), LOCAL_TITLE_MAX_CODE_POINTS);
        return workerFlow().createWorker(main.scope(), sessionId, taskId, main.sessionId(),
                normalizedTitle, "HUMAN", task.projectDir(), clock.now());
    }

    private static String scalarText(Object value) {
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private static String text(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private static String jsonString(String value) {
        if (value == null) {
            return "null";
        }
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\n", "\\n").replace("\r", "\\r") + "\"";
    }

    private static String jsonArray(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return "[]";
        }
        StringBuilder out = new StringBuilder("[");
        for (int i = 0; i < list.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            out.append(jsonString(list.get(i) == null ? null : list.get(i).toString()));
        }
        return out.append(']').toString();
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    private void record(String tenantId, String principalId, String nodeId,
                        PortalEventType type, String detail) {
        if (audit == null) {
            return;
        }
        audit.record(tenantId, principalId, "moss-node", nodeId, type, detail);
    }
}
