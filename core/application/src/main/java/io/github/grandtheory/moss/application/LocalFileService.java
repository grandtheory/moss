package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.NodeFrameStreamSink;
import io.github.grandtheory.moss.application.port.NodeStreamSink;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.ProjectDirRules;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.Task;

/** 只读本地文件授权与 Node RPC 编排；路径最终由 Node realpath/O_NOFOLLOW 裁决。 */
public final class LocalFileService {

    public static final int MAX_ENTRIES = 1000;

    private final SessionStore sessions;
    private final TaskStore tasks;
    private final NodeRegistryService registry;
    private final NodeConnectionPort connections;
    private final IdGenerator ids;
    private final Clock clock;
    private final NodePolicy policy;
    private final PortalAuditService audit;

    public LocalFileService(SessionStore sessions, TaskStore tasks,
                            NodeRegistryService registry, NodeConnectionPort connections,
                            IdGenerator ids, Clock clock, NodePolicy policy,
                            PortalAuditService audit) {
        this.sessions = sessions;
        this.tasks = tasks;
        this.registry = registry;
        this.connections = connections;
        this.ids = ids;
        this.clock = clock;
        this.policy = policy == null ? NodePolicy.defaults() : policy;
        this.audit = audit;
    }

    public record ProjectRef(String projectId, String projectDir, String projectTitle,
                             String nodeId, String mossHome) {
    }

    public record FileEntry(String name, String kind, Long size, Instant mtime) {
    }

    public record FileListing(String path, List<FileEntry> entries) {
    }

    public ProjectRef authorize(String tenantId, String principalId, String nodeId,
                                String sessionId) {
        Session session = sessions.find(sessionId)
                .orElseThrow(() -> new NodeException(NodeException.NOT_FOUND,
                        "这个会话不可用，可能已被归档或无权访问。"));
        if (!session.scope().tenantId().equals(tenantId)
                || !session.scope().principalId().equals(principalId)) {
            throw denied(tenantId, principalId, nodeId, sessionId, "", "session_principal");
        }
        if (!session.nodeId().equals(nodeId) || session.taskId() == null) {
            throw denied(tenantId, principalId, nodeId, sessionId, "", "session_node");
        }
        Task task = tasks.find(session.taskId()).orElse(null);
        if (task == null || !task.tenantId().equals(tenantId)
                || !task.principalId().equals(principalId) || !task.nodeId().equals(nodeId)) {
            throw denied(tenantId, principalId, nodeId, sessionId, "", "task_scope");
        }
        NodeRegistryService.NodeRef ref;
        try {
            ref = registry.requireUsable(tenantId, principalId, nodeId);
        } catch (NodeException unavailable) {
            record(tenantId, principalId, nodeId, null, sessionId, "",
                    false, "node_unavailable:" + unavailable.code());
            throw unavailable;
        }
        if (ref.server()) {
            throw denied(tenantId, principalId, nodeId, sessionId, "", "server_node");
        }
        ProjectDirRules.Validation dir = ProjectDirRules.validateRelative(task.projectDir());
        if (!dir.valid()) {
            throw denied(tenantId, principalId, nodeId, sessionId, "", "project_dir");
        }
        return new ProjectRef(task.taskId(), dir.normalized(), task.title(), nodeId,
                ref.mossHome());
    }

    public FileListing list(String tenantId, String principalId, String nodeId,
                            String sessionId, String rawPath) {
        ProjectRef project = authorize(tenantId, principalId, nodeId, sessionId);
        String path = safeRelative(rawPath, tenantId, principalId, nodeId, sessionId);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "file.list");
        frame.put("requestId", ids.next("req_"));
        frame.put("nodeId", nodeId);
        frame.put("projectId", project.projectId());
        frame.put("projectDir", project.projectDir());
        frame.put("path", path);
        try {
            Map<String, Object> result = connections.request(nodeId, frame,
                    policy.commandTimeout());
            if (Boolean.FALSE.equals(result.get("ok"))) {
                String code = normalizeFileCode(text(result, "errorCode"));
                record(tenantId, principalId, nodeId, project, sessionId, path,
                        false, code);
                throw new NodeException(code,
                        "E_PATH_ESCAPE".equals(code) ? "该路径超出项目目录，无法查看。"
                                : text(result, "message") == null ? "无法读取文件。"
                                : text(result, "message"));
            }
            List<FileEntry> entries = new ArrayList<>();
            Object raw = result.get("entries");
            if (raw instanceof List<?> list) {
                for (Object item : list) {
                    if (!(item instanceof Map<?, ?> map)) {
                        continue;
                    }
                    String name = map.get("name") == null ? "" : map.get("name").toString();
                    if (name.isBlank() || name.contains("/") || name.equals(".") || name.equals("..")) {
                        continue;
                    }
                    String kind = map.get("kind") == null ? "file" : map.get("kind").toString();
                    Long size = map.get("size") instanceof Number number
                            ? number.longValue() : null;
                    Instant mtime = null;
                    if (map.get("mtime") != null) {
                        try {
                            mtime = Instant.parse(map.get("mtime").toString());
                        } catch (RuntimeException ignored) {
                        }
                    }
                    entries.add(new FileEntry(name, kind, size, mtime));
                    if (entries.size() >= MAX_ENTRIES) {
                        break;
                    }
                }
            }
            record(tenantId, principalId, nodeId, project, sessionId, path, true,
                    "entries=" + entries.size());
            return new FileListing(path, entries);
        } catch (NodeCommandException failure) {
            record(tenantId, principalId, nodeId, project, sessionId, path, false,
                    failure.code());
            throw mapFailure(failure);
        }
    }

    public String download(String tenantId, String principalId, String nodeId,
                           String sessionId, String rawPath, NodeStreamSink sink) {
        ProjectRef project = authorize(tenantId, principalId, nodeId, sessionId);
        String path = safeRelative(rawPath, tenantId, principalId, nodeId, sessionId);
        if (path.isEmpty()) {
            throw new NodeException("E_FILE_NOT_REGULAR", "不能下载项目根目录");
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "file.download.open");
        frame.put("requestId", ids.next("str_"));
        frame.put("nodeId", nodeId);
        frame.put("projectId", project.projectId());
        frame.put("projectDir", project.projectDir());
        frame.put("path", path);
        try {
            String requestId = connections.openStream(nodeId, frame, sink,
                    Duration.ofMinutes(30));
            record(tenantId, principalId, nodeId, project, sessionId, path, true, "download");
            return requestId;
        } catch (NodeCommandException failure) {
            record(tenantId, principalId, nodeId, project, sessionId, path, false,
                    failure.code());
            throw mapFailure(failure);
        }
    }

    /** 仅按当前 Principal 归属解析本地会话的 nodeId；不存在/非本地返回访问拒绝。 */
    public String nodeOfSession(String tenantId, String principalId, String sessionId) {
        Session session = sessions.find(sessionId).orElseThrow(() -> new NodeException(
                NodeException.NOT_FOUND, "这个会话不可用，可能已被归档或无权访问。"));
        if (!session.scope().tenantId().equals(tenantId)
                || !session.scope().principalId().equals(principalId)
                || Task.DEFAULT_NODE.equals(session.nodeId())) {
            throw new NodeException(NodeException.NOT_FOUND, "这个会话不可用，可能已被归档或无权访问。");
        }
        return session.nodeId();
    }

    /** v48 DSH 形状的只读文件 RPC（list/stat/read/search）。 */
    public Map<String, Object> rpc(String tenantId, String principalId, String nodeId,
                                   String sessionId, String method, Map<String, Object> params) {
        if (method == null || !List.of("list", "stat", "read", "search").contains(method)) {
            throw new NodeException("local-session/unsupported", "不支持的文件操作");
        }
        ProjectRef project = authorize(tenantId, principalId, nodeId, sessionId);
        String rawPath = params == null ? null
                : params.get("path") == null ? null : params.get("path").toString();
        String rel = normalizeFileRel(project, rawPath, tenantId, principalId, nodeId, sessionId);
        Map<String, Object> cleanParams = new LinkedHashMap<>();
        if (params != null) {
            cleanParams.putAll(params);
        }
        if (!"search".equals(method)) {
            cleanParams.put("path", rel);
        }
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "local.file.rpc");
        frame.put("requestId", ids.next("req_"));
        frame.put("nodeId", nodeId);
        frame.put("sessionId", sessionId);
        frame.put("projectDir", project.projectDir());
        frame.put("method", method);
        frame.put("params", cleanParams);
        try {
            Map<String, Object> response = connections.request(nodeId, frame, policy.commandTimeout());
            Object raw = response.get("result");
            record(tenantId, principalId, nodeId, project, sessionId, rel, true, method);
            if (raw instanceof Map<?, ?> map) {
                Map<String, Object> out = new LinkedHashMap<>();
                map.forEach((k, v) -> out.put(String.valueOf(k), v));
                return out;
            }
            throw new NodeException("workspace-file/not-found", "无法读取路径");
        } catch (NodeCommandException failure) {
            record(tenantId, principalId, nodeId, project, sessionId, rel, false, failure.code());
            throw mapFailure(failure);
        }
    }

    /** v48 只读字节流：返回 streamId；chunk/end/error 通过 sink 回调。 */
    public String openReadBytes(String tenantId, String principalId, String nodeId, String sessionId,
                                Map<String, Object> params, NodeFrameStreamSink sink) {
        ProjectRef project = authorize(tenantId, principalId, nodeId, sessionId);
        String rawPath = params == null ? null
                : params.get("path") == null ? null : params.get("path").toString();
        String rel = normalizeFileRel(project, rawPath, tenantId, principalId, nodeId, sessionId);
        Map<String, Object> cleanParams = new LinkedHashMap<>();
        if (params != null) cleanParams.putAll(params);
        cleanParams.put("path", rel);
        String streamId = ids.next("lfstr_");
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", "local.file.readBytes.open");
        frame.put("streamId", streamId);
        frame.put("nodeId", nodeId);
        frame.put("sessionId", sessionId);
        frame.put("projectDir", project.projectDir());
        frame.put("params", cleanParams);
        try {
            connections.openEventStream(nodeId, frame, sink, Duration.ofMinutes(5));
            record(tenantId, principalId, nodeId, project, sessionId, rel, true, "readBytes");
            return streamId;
        } catch (NodeCommandException failure) {
            record(tenantId, principalId, nodeId, project, sessionId, rel, false, failure.code());
            throw mapFailure(failure);
        }
    }

    public void cancelStream(String tenantId, String principalId, String nodeId, String sessionId,
                             String streamId) {
        authorize(tenantId, principalId, nodeId, sessionId);
        connections.cancelEventStream(nodeId, streamId);
    }

    private String normalizeFileRel(ProjectRef project, String rawPath, String tenantId,
                                    String principalId, String nodeId, String sessionId) {
        if (rawPath == null || rawPath.isBlank() || ".".equals(rawPath.trim())) {
            return "";
        }
        String value = rawPath.trim();
        if (value.indexOf('\0') >= 0 || value.contains("\\")) {
            throw pathEscape(tenantId, principalId, nodeId, sessionId, value, "path_invalid");
        }
        if (value.startsWith("/")) {
            if (value.contains("..")) {
                throw pathEscape(tenantId, principalId, nodeId, sessionId, value, "path_escape");
            }
            String home = project.mossHome();
            if (home.endsWith("/")) home = home.substring(0, home.length() - 1);
            String root = home + "/" + project.projectDir();
            String normalized = value.replaceAll("/+", "/");
            if (normalized.equals(root)) return "";
            if (!normalized.startsWith(root + "/")) {
                throw pathEscape(tenantId, principalId, nodeId, sessionId, value, "path_outside_project");
            }
            value = normalized.substring(root.length() + 1);
        }
        while (value.endsWith("/") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.isEmpty()) return "";
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw pathEscape(tenantId, principalId, nodeId, sessionId, value, "path_escape");
            }
        }
        return value;
    }

    private String safeRelative(String rawPath, String tenantId, String principalId,
                                String nodeId, String sessionId) {
        if (rawPath == null || rawPath.isBlank() || "/".equals(rawPath.trim())) {
            return "";
        }
        String value = rawPath.trim();
        while (value.startsWith("/")) {
            value = value.substring(1);
        }
        while (value.endsWith("/") && value.length() > 1) {
            value = value.substring(0, value.length() - 1);
        }
        if (value.contains("\0") || value.contains("\\")) {
            throw pathEscape(tenantId, principalId, nodeId, sessionId, value, "path_invalid");
        }
        for (String segment : value.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw pathEscape(tenantId, principalId, nodeId, sessionId, value, "path_escape");
            }
        }
        return value;
    }

    private NodeException pathEscape(String tenantId, String principalId, String nodeId,
                                     String sessionId, String path, String reason) {
        record(tenantId, principalId, nodeId, null, sessionId, path, false, reason);
        return new NodeException("E_PATH_ESCAPE", "该路径超出项目目录，无法查看。");
    }

    private NodeException denied(String tenantId, String principalId, String nodeId,
                                 String sessionId, String path, String reason) {
        record(tenantId, principalId, nodeId, null, sessionId, path, false, reason);
        return new NodeException(NodeException.ACCESS_DENIED, "没有权限查看文件。");
    }

    private NodeException mapFailure(NodeCommandException failure) {
        if (NodeCommandException.OFFLINE.equals(failure.code())
                || NodeCommandException.TIMEOUT.equals(failure.code())) {
            return new NodeException(NodeException.OFFLINE, "节点离线，暂时无法打开这个会话。");
        }
        String code = normalizeFileCode(failure.code());
        if ("E_PATH_ESCAPE".equals(code)) {
            return new NodeException("E_PATH_ESCAPE", "该路径超出项目目录，无法查看。");
        }
        if ("E_PERMISSION".equals(code) || "E_FILE_TOO_MANY".equals(code)
                || "E_FILE_NOT_REGULAR".equals(code)) {
            return new NodeException(code, failure.getMessage());
        }
        return new NodeException(NodeException.ACCESS_DENIED, "无法读取文件。");
    }

    private static String normalizeFileCode(String raw) {
        if (raw == null || raw.isBlank()) {
            return "E_FILE_FAILED";
        }
        return switch (raw) {
            case "E_PROJECT_DIR_TRAVERSAL", "E_PROJECT_DIR_SYMLINK",
                    "E_PROJECT_DIR_OUTSIDE_HOME", "E_PROJECT_DIR_ABSOLUTE",
                    "E_PATH_ESCAPE" -> "E_PATH_ESCAPE";
            default -> raw;
        };
    }

    private void record(String tenantId, String principalId, String nodeId, ProjectRef project,
                        String sessionId, String path, boolean allowed, String detail) {
        if (audit == null) {
            return;
        }
        String payload = "{\"nodeId\":\"" + safe(nodeId) + "\",\"projectId\":\""
                + safe(project == null ? null : project.projectId())
                + "\",\"sessionId\":\"" + safe(sessionId) + "\",\"path\":\""
                + safe(path) + "\",\"detail\":\"" + safe(detail) + "\"}";
        audit.record(tenantId, principalId, "moss-node", nodeId,
                allowed ? PortalEventType.NODE_FILE_ALLOWED : PortalEventType.NODE_FILE_DENIED,
                payload);
    }

    private static String text(Map<String, Object> map, String key) {
        Object value = map.get(key);
        return value == null || value.toString().isBlank() ? null : value.toString();
    }

    private static String safe(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
