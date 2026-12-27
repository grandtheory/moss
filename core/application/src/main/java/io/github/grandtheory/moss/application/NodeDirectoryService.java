package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.domain.ProjectDirRules;

/** 项目目录/本地会话的 Node 命令编排：Control 校验语法，Node 负责真实路径与创建。 */
public final class NodeDirectoryService {

    private final NodeRegistryService registry;
    private final NodeConnectionPort connections;
    private final IdGenerator ids;
    private final NodePolicy policy;

    public NodeDirectoryService(NodeRegistryService registry, NodeConnectionPort connections,
                                IdGenerator ids, NodePolicy policy, Clock clock) {
        this.registry = registry;
        this.connections = connections;
        this.ids = ids;
        this.policy = policy == null ? NodePolicy.defaults() : policy;
    }

    public record ValidationResult(boolean valid, String normalizedDir, String predictedDir,
                                   String mossHome, String errorCode, String message) {
    }

    public record PreparedDir(String projectDir, boolean created, String mossHome) {
    }

    public record SessionEnsured(String sessionId, boolean created) {
    }

    /** 只读预检：不创建目录。 */
    public ValidationResult validate(String tenantId, String principalId, String nodeId,
                                     String projectName, String requestedDir) {
        NodeRegistryService.NodeRef ref = requireLocalUsable(tenantId, principalId, nodeId);
        String predicted = projectName == null || projectName.isBlank()
                ? null : ProjectDirRules.autoDir(projectName.trim());
        Map<String, Object> frame = baseFrame("project.validate", nodeId);
        frame.put("projectName", projectName == null ? "" : projectName.trim());
        boolean auto = requestedDir == null || requestedDir.isBlank();
        frame.put("auto", auto);
        if (!auto) {
            ProjectDirRules.Validation syntax = ProjectDirRules.validateRelative(requestedDir);
            if (!syntax.valid()) {
                return new ValidationResult(false, null, predicted, ref.mossHome(),
                        syntax.code(), "目录不合法");
            }
            frame.put("projectDir", syntax.normalized());
        }
        try {
            Map<String, Object> result = connections.request(nodeId, frame, policy.commandTimeout());
            boolean ok = !Boolean.FALSE.equals(result.get("ok"));
            String code = text(result, "errorCode");
            if (!ok) {
                return new ValidationResult(false, null,
                        text(result, "predictedDir") == null ? predicted : text(result, "predictedDir"),
                        ref.mossHome(), code == null ? NodeException.DIR_INVALID : code,
                        text(result, "message"));
            }
            String normalized = text(result, "normalizedDir");
            String nodePredicted = text(result, "predictedDir");
            return new ValidationResult(true, normalized,
                    nodePredicted == null ? predicted : nodePredicted,
                    ref.mossHome(), null, null);
        } catch (NodeCommandException failure) {
            throw mapFailure(failure);
        }
    }

    /** 真正创建/复用目录；自动目录由 Node 原子分配冲突后缀并返回实际相对路径。 */
    public PreparedDir prepare(String tenantId, String principalId, String nodeId,
                               String projectId, String projectName, String requestedDir) {
        NodeRegistryService.NodeRef ref = requireLocalUsable(tenantId, principalId, nodeId);
        Map<String, Object> frame = baseFrame("project.prepare", nodeId);
        frame.put("projectId", projectId);
        frame.put("projectName", projectName == null ? "" : projectName.trim());
        boolean auto = requestedDir == null || requestedDir.isBlank();
        frame.put("auto", auto);
        if (!auto) {
            ProjectDirRules.Validation syntax = ProjectDirRules.validateRelative(requestedDir);
            if (!syntax.valid()) {
                throw new NodeException(syntax.code(), "目录不合法", "projectDir");
            }
            frame.put("projectDir", syntax.normalized());
        }
        try {
            Map<String, Object> result = connections.request(nodeId, frame, commandTimeout());
            if (Boolean.FALSE.equals(result.get("ok"))) {
                String code = text(result, "errorCode");
                throw new NodeException(code == null ? NodeException.DIR_CREATE_FAILED : code,
                        text(result, "message") == null ? "目录创建失败" : text(result, "message"),
                        "projectDir");
            }
            String dir = text(result, "projectDir");
            ProjectDirRules.Validation validation = ProjectDirRules.validateRelative(dir);
            if (!validation.valid()) {
                throw new NodeException(NodeException.DIR_INVALID, "节点返回的项目目录不合法",
                        "projectDir");
            }
            boolean created = Boolean.TRUE.equals(result.get("created"));
            return new PreparedDir(validation.normalized(), created, ref.mossHome());
        } catch (NodeCommandException failure) {
            throw mapFailure(failure);
        }
    }

    /** 幂等确保本地 DSH 会话存在（workspace + controller.create）。 */
    public SessionEnsured ensureSession(String tenantId, String principalId, String nodeId,
                                        String sessionId, String projectId, String projectTitle,
                                        String projectDir) {
        requireLocalUsable(tenantId, principalId, nodeId);
        ProjectDirRules.Validation dir = ProjectDirRules.validateRelative(projectDir);
        if (!dir.valid()) {
            throw new NodeException(dir.code(), "项目目录不合法", "projectDir");
        }
        Map<String, Object> frame = baseFrame("session.ensure", nodeId);
        frame.put("sessionId", sessionId);
        frame.put("projectId", projectId);
        frame.put("projectTitle", projectTitle == null ? "" : projectTitle);
        frame.put("projectDir", dir.normalized());
        try {
            Map<String, Object> result = connections.request(nodeId, frame, sessionCommandTimeout());
            if (Boolean.FALSE.equals(result.get("ok"))) {
                String code = text(result, "errorCode");
                throw new NodeException(code == null ? "E_SESSION_CREATE_FAILED" : code,
                        text(result, "message") == null ? "本地会话创建失败"
                                : text(result, "message"));
            }
            return new SessionEnsured(text(result, "sessionId") == null
                    ? sessionId : text(result, "sessionId"),
                    Boolean.TRUE.equals(result.get("created")));
        } catch (NodeCommandException failure) {
            throw mapFailure(failure);
        }
    }

    public NodeRegistryService.NodeRef requireLocalUsable(String tenantId, String principalId,
                                                         String nodeId) {
        NodeRegistryService.NodeRef ref = registry.requireUsable(tenantId, principalId, nodeId);
        if (ref.server()) {
            throw new NodeException(NodeException.NOT_FOUND, "server 节点不需要本地目录命令");
        }
        return ref;
    }

    private Map<String, Object> baseFrame(String type, String nodeId) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("type", type);
        frame.put("requestId", ids.next("req_"));
        frame.put("nodeId", nodeId);
        return frame;
    }

    private Duration commandTimeout() {
        return policy.commandTimeout();
    }

    /** session.ensure 要等本地 DSH 冷启动/workspace 注册，至少给 30s。 */
    private Duration sessionCommandTimeout() {
        Duration configured = policy.commandTimeout();
        Duration minimum = Duration.ofSeconds(30);
        return configured.compareTo(minimum) >= 0 ? configured : minimum;
    }

    private static String text(Map<String, Object> map, String key) {
        Object value = map.get(key);
        if (value == null) {
            return null;
        }
        String text = value.toString();
        return text.isBlank() ? null : text;
    }

    private NodeException mapFailure(NodeCommandException failure) {
        String code = failure.code();
        if (code != null && (code.startsWith("E_PROJECT_DIR") || code.startsWith("E_SESSION"))) {
            return new NodeException(code, failure.getMessage(), "projectDir");
        }
        if (NodeCommandException.OFFLINE.equals(code) || NodeCommandException.TIMEOUT.equals(code)) {
            return new NodeException(NodeException.OFFLINE,
                    "节点离线，暂时无法完成本地操作。请确认 Mac 上的 moss node 正在运行后重试。");
        }
        return new NodeException(NodeException.DIR_CREATE_FAILED,
                failure.getMessage() == null ? "节点命令失败" : failure.getMessage());
    }
}
