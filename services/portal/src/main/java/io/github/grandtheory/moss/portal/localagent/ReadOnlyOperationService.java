package io.github.grandtheory.moss.portal.localagent;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import cn.grandtheory.lattice.sdk.LatticeException;
import cn.grandtheory.lattice.sdk.model.CommandOptions;
import cn.grandtheory.lattice.sdk.model.CommandOutcome;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/**
 * 唯一只读调用入口：先按 5 个只读 operation 白名单拒绝（写操作不触达 Lattice），
 * 再校验边/在线状态，经当前 Principal 的 Main Agent 节点 invoke 并解包。
 */
public final class ReadOnlyOperationService {

    public static final Set<String> READ_ONLY = Set.of(
            "project.list", "project.get", "session.list", "session.get", "todo.list");
    private static final Set<String> WRITE_OPERATIONS = Set.of(
            "project.create", "session.create", "session.message.append", "session.rename",
            "session.markRead", "session.cancel", "todo.create", "todo.update");
    private static final Set<String> ARCHIVED = Set.of("all", "hide", "only");
    private static final Set<String> TODO_STATES = Set.of(
            "OPEN", "RESOLVED", "EXPIRED", "CANCELLED", "all");

    private final LocalAgentProperties properties;
    private final LocalAgentAuthorizer authorizer;
    private final MainAgentNodeManager nodeManager;
    private final LocalAgentAudit audit;

    public ReadOnlyOperationService(LocalAgentProperties properties,
                                    LocalAgentAuthorizer authorizer,
                                    MainAgentNodeManager nodeManager,
                                    LocalAgentAudit audit) {
        this.properties = properties;
        this.authorizer = authorizer;
        this.nodeManager = nodeManager;
        this.audit = audit;
    }

    /** 经当前用户 Main Agent 节点调用 Project Agent 只读 operation，返回内层 payload。 */
    public Map<String, Object> invokeReadOnly(String tenantId, String principalId,
                                              String agentId, String operation,
                                              Map<String, Object> args) {
        String safeAgent = LocalAgentAudit.safe(agentId);
        if (operation == null || !READ_ONLY.contains(operation)) {
            String reason = operation != null && WRITE_OPERATIONS.contains(operation)
                    ? "WRITE_OPERATION" : "OPERATION_NOT_ALLOWED";
            audit.denied(tenantId, principalId, safeAgent, reason);
            throw new LocalAgentException(LocalAgentErrorCode.WRITE_FORBIDDEN,
                    "本地 Agent 在本版仅支持只读查看");
        }
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        Map<String, Object> normalized = validateArgs(operation, args);
        authorizer.requireOnlineTarget(tenantId, principalId, agentId);
        try {
            Map<String, Object> payload = execute(principalId, agentId, operation, normalized);
            audit.invoked(tenantId, principalId, safeAgent, operation, true, null);
            return payload;
        } catch (LocalAgentException failure) {
            audit.invoked(tenantId, principalId, safeAgent, operation, false,
                    failure.code().wire());
            throw failure;
        }
    }

    private Map<String, Object> execute(String principalId, String agentId, String operation,
                                        Map<String, Object> args) {
        try (MainAgentNodeManager.NodeLease lease = nodeManager.acquire(principalId)) {
            CommandOptions options = CommandOptions.builder()
                    .deadlineAt(Instant.now().plus(properties.requestTimeout()))
                    .build();
            var future = lease.node().invoke(agentId, operation, args, options);
            CommandOutcome outcome;
            try {
                outcome = future.get(properties.requestTimeout().plusSeconds(2).toMillis(),
                        TimeUnit.MILLISECONDS);
            } catch (TimeoutException timeout) {
                future.cancel(true);
                throw LocalAgentException.unavailable("本地 Agent 响应超时");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw LocalAgentException.unavailable("本地 Agent 调用被中断");
            } catch (CancellationException cancelled) {
                throw LocalAgentException.unavailable("本地 Agent 调用已取消");
            } catch (ExecutionException failed) {
                Throwable cause = failed.getCause();
                if (cause instanceof LocalAgentException local) {
                    throw local;
                }
                if (cause instanceof LatticeException lattice) {
                    throw SdkLocalAgentCaller.map(lattice);
                }
                throw LocalAgentException.unavailable("本地 Agent 暂不可用");
            }
            if (!outcome.succeeded()) {
                throw outcomeFailure(outcome);
            }
            return unwrap(outcome.result());
        }
    }

    private static LocalAgentException outcomeFailure(CommandOutcome outcome) {
        String code = outcome.errorCode();
        if (code == null || code.isBlank()) {
            Map<String, Object> result = outcome.result();
            Object error = result.get("error");
            if (error instanceof Map<?, ?> map && map.get("code") instanceof String text) {
                code = text;
            }
        }
        String normalized = code == null ? "" : code.trim();
        return switch (normalized) {
            case "E_FORBIDDEN" -> LocalAgentException.forbidden();
            case "E_PROJECT_NOT_FOUND", "E_SESSION_NOT_FOUND", "E_TODO_NOT_FOUND" ->
                    LocalAgentException.notFound();
            case "E_VALIDATION" -> LocalAgentException.validation("本地 Agent 参数不合法");
            case "E_UNAVAILABLE", "E_TIMEOUT", "E_DEADLINE_EXCEEDED" ->
                    LocalAgentException.unavailable("本地 Agent 暂不可用");
            default -> new LocalAgentException(LocalAgentErrorCode.ERROR,
                    "本地 Agent 返回错误");
        };
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> unwrap(Map<String, Object> outer) {
        if (outer == null
                || !(outer.get("accepted") instanceof Boolean accepted) || !accepted
                || !(outer.get("result") instanceof Map<?, ?> inner)) {
            throw new LocalAgentException(LocalAgentErrorCode.PROTOCOL,
                    "本地 Agent 响应格式不符合约定");
        }
        return stringKeyed(inner);
    }

    static Map<String, Object> validateArgs(String operation, Map<String, Object> args) {
        Map<String, Object> raw = args == null ? Map.of() : args;
        Map<String, Object> out = new LinkedHashMap<>();
        switch (operation) {
            case "project.list" -> {
                allowKeys(raw, Set.of("archived", "cursor", "limit"));
                putArchived(raw, out);
                putCursor(raw, out);
                putLimit(raw, out);
            }
            case "project.get" -> {
                allowKeys(raw, Set.of("projectId"));
                putRequiredId(raw, out, "projectId");
            }
            case "session.list" -> {
                allowKeys(raw, Set.of("projectId", "cursor", "limit"));
                putOptionalId(raw, out, "projectId");
                putCursor(raw, out);
                putLimit(raw, out);
            }
            case "session.get" -> {
                allowKeys(raw, Set.of("sessionId"));
                putRequiredId(raw, out, "sessionId");
            }
            case "todo.list" -> {
                allowKeys(raw, Set.of("projectId", "sessionId", "state", "cursor", "limit"));
                putOptionalId(raw, out, "projectId");
                putOptionalId(raw, out, "sessionId");
                if (raw.containsKey("state") && raw.get("state") != null) {
                    Object state = raw.get("state");
                    if (!(state instanceof String text) || !TODO_STATES.contains(text)) {
                        throw LocalAgentException.validation("todo state 不合法");
                    }
                    out.put("state", text);
                }
                putCursor(raw, out);
                putLimit(raw, out);
            }
            default -> throw new LocalAgentException(LocalAgentErrorCode.WRITE_FORBIDDEN,
                    "本地 Agent 在本版仅支持只读查看");
        }
        return out;
    }

    private static void allowKeys(Map<String, Object> raw, Set<String> allowed) {
        for (String key : raw.keySet()) {
            if (!allowed.contains(key)) {
                throw LocalAgentException.validation("存在不支持的参数: " + key);
            }
        }
    }

    private static void putArchived(Map<String, Object> raw, Map<String, Object> out) {
        if (!raw.containsKey("archived") || raw.get("archived") == null) {
            return;
        }
        Object value = raw.get("archived");
        if (!(value instanceof String text) || !ARCHIVED.contains(text)) {
            throw LocalAgentException.validation("archived 不合法");
        }
        out.put("archived", text);
    }

    private static void putRequiredId(Map<String, Object> raw, Map<String, Object> out,
                                      String key) {
        Object value = raw.get(key);
        if (!(value instanceof String text) || !validId(text)) {
            throw LocalAgentException.validation(key + " 不合法");
        }
        out.put(key, text);
    }

    private static void putOptionalId(Map<String, Object> raw, Map<String, Object> out,
                                      String key) {
        if (!raw.containsKey(key) || raw.get(key) == null) {
            return;
        }
        putRequiredId(raw, out, key);
    }

    private static void putCursor(Map<String, Object> raw, Map<String, Object> out) {
        if (!raw.containsKey("cursor") || raw.get("cursor") == null) {
            return;
        }
        Object value = raw.get("cursor");
        if (!(value instanceof String text) || text.length() > 4096
                || text.chars().anyMatch(ch -> ch < 0x20 || ch == 0x7f)) {
            throw LocalAgentException.validation("cursor 不合法");
        }
        out.put("cursor", text);
    }

    private static void putLimit(Map<String, Object> raw, Map<String, Object> out) {
        if (!raw.containsKey("limit") || raw.get("limit") == null) {
            return;
        }
        Object value = raw.get("limit");
        if (!(value instanceof Number number)
                || number.doubleValue() != Math.rint(number.doubleValue())) {
            throw LocalAgentException.validation("limit 不合法");
        }
        int limit = number.intValue();
        if (limit < 1 || limit > 100) {
            throw LocalAgentException.validation("limit 超出范围");
        }
        out.put("limit", limit);
    }

    private static boolean validId(String value) {
        return value != null && !value.isBlank() && value.length() <= 200
                && value.chars().noneMatch(ch -> ch < 0x20 || ch == 0x7f);
    }

    private static Map<String, Object> stringKeyed(Map<?, ?> raw) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String key) {
                map.put(key, entry.getValue());
            }
        }
        return map;
    }
}
