package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.Node;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.ProjectDirRules;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventSource;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;

/** 本地会话 Portal 路由、管理语义与 catalog；所有操作以 sessionId → nodeId 校验归属。 */
public final class LocalSessionService {

    private static final int TITLE_MAX = 200;
    private static final java.util.Set<String> STREAM_METHODS = java.util.Set.of(
            "follow", "observeEvent", "observeProjections", "observeState");
    private static final java.util.Set<String> UNARY_METHODS = java.util.Set.of(
            "prompt", "cancel", "rename", "page", "events", "state", "wait",
            "projections", "updateQueue", "selectModel", "modelCatalog");

    private final SessionStore sessions;
    private final TaskStore tasks;
    private final NodeRegistryService registry;
    private final NodeConnectionPort connections;
    private final SessionEventStore events;
    private final NodeAssignmentService assignments;
    private final IdGenerator ids;
    private final Clock clock;
    private final NodePolicy policy;
    private final PortalAuditService audit;

    public LocalSessionService(SessionStore sessions, TaskStore tasks,
                               NodeRegistryService registry, NodeConnectionPort connections,
                               SessionEventStore events, NodeAssignmentService assignments,
                               IdGenerator ids, Clock clock, NodePolicy policy,
                               PortalAuditService audit) {
        this.sessions = sessions;
        this.tasks = tasks;
        this.registry = registry;
        this.connections = connections;
        this.events = events;
        this.assignments = assignments;
        this.ids = ids;
        this.clock = clock;
        this.policy = policy == null ? NodePolicy.defaults() : policy;
        this.audit = audit;
    }

    public record LocalRef(Session session, Task task, Node node, NodeStatus status) {
    }

    public LocalRef authorize(String tenantId, String principalId, String sessionId) {
        Session session = sessions.find(sessionId).orElse(null);
        if (session == null || !session.scope().tenantId().equals(tenantId)
                || !session.scope().principalId().equals(principalId)
                || Task.DEFAULT_NODE.equals(session.nodeId()) || session.taskId() == null) {
            throw new NodeException(NodeException.NOT_FOUND,
                    "这个会话不可用，可能已被归档或无权访问。");
        }
        Task task = tasks.find(session.taskId()).orElse(null);
        if (task == null || !task.tenantId().equals(tenantId)
                || !task.principalId().equals(principalId)
                || !task.nodeId().equals(session.nodeId())) {
            throw new NodeException(NodeException.NOT_FOUND,
                    "这个会话不可用，可能已被归档或无权访问。");
        }
        if (!ProjectDirRules.validateRelative(task.projectDir()).valid()) {
            throw new NodeException(NodeException.NOT_FOUND, "项目目录不合法");
        }
        Node node = registry.findOwnedByNameOrId(tenantId, principalId, session.nodeId());
        if (node == null) {
            throw new NodeException(NodeException.NOT_FOUND, "节点不存在");
        }
        return new LocalRef(session, task, node, registry.statusOf(node));
    }

    public void requireOnline(LocalRef ref) {
        switch (ref.status()) {
            case ONLINE -> { }
            case REVOKED -> throw new NodeException(NodeException.REVOKED, "节点已撤销");
            case INCOMPATIBLE -> throw new NodeException(NodeException.INCOMPATIBLE, "节点版本不兼容");
            case OFFLINE, UNKNOWN -> throw new NodeException(NodeException.OFFLINE, "节点离线");
        }
        if (ref.status() == NodeStatus.ONLINE && !connections.isConnected(ref.node().nodeId())) {
            throw new NodeException(NodeException.OFFLINE, "节点离线");
        }
    }

    public Map<String, Object> catalog(String tenantId, String principalId) {
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("generatedAt", clock.now().toString());
        List<Map<String, Object>> nodes = new ArrayList<>();
        for (NodeRegistryService.NodeView view : registry.listNodes(tenantId, principalId)) {
            if (view.builtin()) {
                continue;
            }
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("nodeId", view.nodeId());
            node.put("name", view.name());
            node.put("status", view.status() == null ? "unknown" : view.status().wire());
            if (view.reason() != null) node.put("reason", view.reason());
            if (view.lastSeenAt() != null) node.put("lastSeenAt", view.lastSeenAt().toString());
            if (view.agentVersion() != null) node.put("agentVersion", view.agentVersion());
            if (view.dshVersion() != null) node.put("dshVersion", view.dshVersion());
            if (view.mossHome() != null) node.put("mossHome", view.mossHome());
            nodes.add(node);
        }
        List<Map<String, Object>> sessionList = new ArrayList<>();
        for (Task task : tasks.list(tenantId, principalId, ArchivedFilter.ALL)) {
            if (Task.DEFAULT_NODE.equals(task.nodeId())) {
                continue;
            }
            for (Session session : sessions.listByTask(tenantId, principalId, task.taskId())) {
                if (session.status() == SessionStatus.ENDED
                        || !task.nodeId().equals(session.nodeId())) {
                    continue;
                }
                sessionList.add(sessionSummary(session, task));
            }
        }
        response.put("nodes", nodes);
        response.put("sessions", sessionList);
        return response;
    }

    public Map<String, Object> context(String tenantId, String principalId, String sessionId) {
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        Map<String, Object> out = sessionSummary(ref.session(), ref.task());
        out.put("nodeId", ref.node().nodeId());
        out.put("nodeName", ref.node().nodeName());
        out.put("nodeStatus", ref.status().wire());
        out.put("reason", reasonOf(ref));
        out.put("mossHome", ref.node().mossHome());
        out.put("projectDir", ref.task().projectDir());
        out.put("taskArchived", ref.task().archived());
        return out;
    }

    private Map<String, Object> sessionSummary(Session session, Task task) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sessionId", session.sessionId());
        out.put("nodeId", session.nodeId());
        String nodeName = registry.nodeName(session.scope().tenantId(),
                session.scope().principalId(), session.nodeId());
        out.put("nodeName", nodeName == null ? session.nodeId() : nodeName);
        NodeStatus status = registry.statusOfNode(session.scope().tenantId(),
                session.scope().principalId(), session.nodeId());
        out.put("nodeStatus", status.wire());
        out.put("taskId", task.taskId());
        out.put("taskTitle", task.title());
        out.put("taskArchived", task.archived());
        out.put("projectDir", task.projectDir());
        String title = session.title();
        out.put("title", title);
        out.put("displayTitle", title == null || title.isBlank() ? "新会话" : title);
        out.put("lastActiveAt", session.lastActiveAt().toString());
        out.put("updatedAt", session.lastActiveAt().toEpochMilli());
        out.put("running", assignments != null && assignments.localSessionRunning(session.sessionId()));
        out.put("pendingInteraction", assignments != null
                && assignments.localSessionPending(session.sessionId()));
        out.put("completionUnread", completionUnread(session));
        out.put("blank", events == null
                || events.latestOfType(session.sessionId(), SessionEventType.TURN_STARTED).isEmpty());
        out.put("archived", session.archivedAt() != null);
        out.put("lastReadSeq", session.lastReadSeq());
        return out;
    }

    private boolean completionUnread(Session session) {
        if (events == null) return false;
        Optional<SessionEvent> ended = events.latestOfType(session.sessionId(), SessionEventType.TURN_ENDED);
        if (ended.isEmpty()) return false;
        Optional<SessionEvent> read = events.latestOfType(session.sessionId(), SessionEventType.SESSION_READ);
        return read.isEmpty() || read.get().seq() < ended.get().seq();
    }

    private String reasonOf(LocalRef ref) {
        if (ref.status() == NodeStatus.REVOKED) return "已撤销";
        if (ref.status() == NodeStatus.INCOMPATIBLE) return "版本不兼容，请升级 moss node 后重试。";
        return ref.status() == NodeStatus.ONLINE ? null : "离线";
    }

    public String openStream(String tenantId, String principalId, String sessionId,
                             String method, Map<String, Object> request, NodeFrameStreamSink sink) {
        if (method == null || !STREAM_METHODS.contains(method)) {
            throw new NodeException("local-session/unsupported", "本地会话不支持该方法");
        }
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        requireOnline(ref);
        if (!sessionId.equals(requestedSessionId(request))) {
            throw new NodeException("local-session/invalid-request", "会话标识不一致");
        }
        String streamId = ids.next("lstr_");
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "local.session.stream.open");
        frame.put("streamId", streamId);
        frame.put("nodeId", ref.node().nodeId());
        frame.put("sessionId", sessionId);
        frame.put("method", method);
        frame.put("params", Map.of("request", request));
        connections.openEventStream(ref.node().nodeId(), frame, sink, Duration.ZERO);
        record(ref, PortalEventType.NODE_SESSION_ROUTED, "stream:" + method);
        return streamId;
    }

    public void cancelStream(String tenantId, String principalId, String sessionId, String streamId) {
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        connections.cancelEventStream(ref.node().nodeId(), streamId);
    }

    public Map<String, Object> rpc(String tenantId, String principalId, String sessionId,
                                   String method, Map<String, Object> request) {
        if (method == null || !UNARY_METHODS.contains(method)) {
            throw new NodeException("local-session/unsupported", "本地会话不支持该方法");
        }
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        requireOnline(ref);
        if (!"modelCatalog".equals(method)) {
            if (request == null || !sessionId.equals(requestedSessionId(request))) {
                throw new NodeException("local-session/invalid-request", "会话标识不一致");
            }
        }
        if ("prompt".equals(method)) {
            Object content = request.get("content");
            if (!(content instanceof List<?> parts) || parts.isEmpty() || parts.stream().anyMatch(part ->
                    !(part instanceof Map<?, ?> map) || !"text".equals(map.get("type"))
                            || !(map.get("text") instanceof String))) {
                return dshError("local-session/unsupported", "本地会话只支持文本消息");
            }
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "local.session.rpc");
        frame.put("requestId", ids.next("req_"));
        frame.put("nodeId", ref.node().nodeId());
        frame.put("sessionId", sessionId);
        frame.put("projectDir", ref.task().projectDir());
        frame.put("method", method);
        frame.put("params", Map.of("request", request == null ? Map.of() : request));
        Map<String, Object> response;
        try {
            Duration timeout = "wait".equals(method) ? Duration.ofSeconds(45)
                    : policy.commandTimeout().compareTo(Duration.ofSeconds(20)) > 0
                            ? policy.commandTimeout() : Duration.ofSeconds(20);
            response = connections.request(ref.node().nodeId(), frame, timeout);
        } catch (NodeCommandException failure) {
            recordDenied(ref, "rpc:" + method + ":" + failure.code());
            return dshError(NodeException.OFFLINE, "与本地节点的连接中断。");
        }
        Object raw = response.get("result");
        Map<String, Object> result = raw instanceof Map<?, ?> map ? copyMap(map)
                : dshError("local-dsh/invalid-response", "本地服务响应不合法");
        if ("rename".equals(method) && Boolean.TRUE.equals(result.get("ok"))) {
            Object value = result.get("value");
            if (value instanceof Map<?, ?> map && map.get("title") instanceof String title) {
                applyTitle(ref.session(), title);
            }
        }
        record(ref, PortalEventType.NODE_SESSION_ROUTED, "rpc:" + method);
        return result;
    }

    private void applyTitle(Session session, String rawTitle) {
        String title = rawTitle == null ? "" : rawTitle.trim();
        if (title.isEmpty() || title.codePointCount(0, title.length()) > TITLE_MAX) {
            return;
        }
        Session next = session.withTitle(title);
        sessions.save(next);
        events.append(new SessionEvent(0, "evt_local_title_" + UUID.randomUUID(),
                session.scope().tenantId(), session.scope().principalId(), session.taskId(),
                session.sessionId(), SessionEventType.SESSION_TITLE_CHANGED,
                "{}", clock.now(), null, SessionEventSource.HUMAN, null));
    }

    public Map<String, Object> read(String tenantId, String principalId, String sessionId, long seq) {
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        long target = Math.max(ref.session().lastReadSeq(), Math.max(0, seq));
        sessions.updateLastReadSeq(sessionId, target);
        events.append(new SessionEvent(0, "evt_local_read_" + UUID.randomUUID(),
                tenantId, principalId, ref.task().taskId(), sessionId,
                SessionEventType.SESSION_READ, "{\"seq\":" + target + "}", clock.now(),
                null, SessionEventSource.HUMAN, null));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lastReadSeq", target);
        return out;
    }

    public Map<String, Object> archive(String tenantId, String principalId, String sessionId,
                                       boolean archived) {
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        if (ref.session().status() == SessionStatus.ENDED && archived) {
            throw new NodeException(NodeException.NOT_FOUND, "这个会话不可用，可能已被归档或无权访问。");
        }
        Instant now = archived ? clock.now() : null;
        sessions.updateArchivedAt(sessionId, now);
        record(ref, PortalEventType.NODE_SESSION_ROUTED, archived ? "archive" : "unarchive");
        return context(tenantId, principalId, sessionId);
    }

    public void delete(String tenantId, String principalId, String sessionId) {
        LocalRef ref = authorize(tenantId, principalId, sessionId);
        if (ref.session().status() == SessionStatus.ENDED) {
            return;
        }
        if (assignments != null && assignments.localSessionRunning(sessionId)) {
            throw new NodeException(NodeException.UNAVAILABLE, "会话运行中，不能删除");
        }
        sessions.save(ref.session().withStatus(SessionStatus.ENDED, clock.now()));
        events.append(new SessionEvent(0, "evt_local_deleted_" + UUID.randomUUID(),
                tenantId, principalId, ref.task().taskId(), sessionId,
                SessionEventType.SESSION_ENDED, "{\"reason\":\"local-deleted\"}", clock.now(),
                null, SessionEventSource.HUMAN, null));
        record(ref, PortalEventType.NODE_SESSION_ROUTED, "delete");
    }

    /** DSH 会话请求有的用顶层 sessionId，follow/page 等用 address.sessionId。 */
    private static String requestedSessionId(Map<String, Object> request) {
        if (request == null) return null;
        Object direct = request.get("sessionId");
        if (direct != null) return String.valueOf(direct);
        Object address = request.get("address");
        if (address instanceof Map<?, ?> map && map.get("sessionId") != null) {
            return String.valueOf(map.get("sessionId"));
        }
        return null;
    }

    private static Map<String, Object> dshError(String code, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("details", Map.of());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", false);
        out.put("error", error);
        return out;
    }

    private static Map<String, Object> copyMap(Map<?, ?> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        raw.forEach((k, v) -> out.put(String.valueOf(k), v));
        return out;
    }

    private void record(LocalRef ref, PortalEventType type, String detail) {
        if (audit == null) return;
        audit.record(ref.session().scope().tenantId(), ref.session().scope().principalId(),
                "moss-node", ref.node().nodeId(), type, "{\"sessionId\":\"" + ref.session().sessionId()
                        + "\",\"detail\":\"" + detail.replace("\"", "") + "\"}");
    }

    private void recordDenied(LocalRef ref, String detail) {
        record(ref, PortalEventType.NODE_DISPATCH_DENIED, detail);
    }
}
