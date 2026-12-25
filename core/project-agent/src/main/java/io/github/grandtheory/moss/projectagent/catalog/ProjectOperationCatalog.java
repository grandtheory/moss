package io.github.grandtheory.moss.projectagent.catalog;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import tools.jackson.databind.json.JsonMapper;

/** Project Agent 的 14 个 operation 描述符；字段与 outbound-api-contract §4 对齐。 */
public final class ProjectOperationCatalog {

    public static final List<String> ORDER = List.of(
            "project.list", "project.get", "project.create",
            "session.list", "session.get", "session.create",
            "session.message.append", "session.rename", "session.markRead",
            "session.cancel", "session.events.subscribe",
            "todo.list", "todo.create", "todo.update");

    public record Descriptor(
            String name,
            String version,
            String description,
            Map<String, Object> inputSchema,
            Map<String, Object> outputSchema,
            String sideEffect,
            List<String> requiredActions,
            boolean idempotent,
            long timeoutMs,
            List<String> errors,
            List<String> examples,
            Map<String, Object> metadata) {

        public Map<String, Object> toMap() {
            LinkedHashMap<String, Object> out = new LinkedHashMap<>();
            out.put("name", name);
            out.put("version", version);
            out.put("description", description);
            out.put("inputSchema", inputSchema);
            out.put("outputSchema", outputSchema);
            out.put("sideEffect", sideEffect);
            out.put("requiredActions", requiredActions);
            out.put("idempotent", idempotent);
            out.put("timeoutMs", timeoutMs);
            out.put("errors", errors);
            out.put("examples", examples);
            out.put("metadata", metadata);
            return out;
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final List<Descriptor> DESCRIPTORS = build();

    private ProjectOperationCatalog() {
    }

    public static List<Descriptor> descriptors() {
        return DESCRIPTORS;
    }

    public static List<String> names() {
        return ORDER;
    }

    public static Optional<Descriptor> find(String name) {
        return DESCRIPTORS.stream().filter(d -> d.name().equals(name)).findFirst();
    }

    private static List<Descriptor> build() {
        List<Descriptor> list = new ArrayList<>();
        list.add(op("project.list",
                "列出当前 Principal 的项目（Task），按 updatedAt 降序、projectId 升序。",
                obj(props(
                        "archived", nullableEnumOf("all", "hide", "only"),
                        "cursor", nullableString(),
                        "limit", nullableInteger(1, 100)), List.of()),
                page(projectView()),
                "READ", List.of("project:read"), true, 5000L,
                List.of("E_VALIDATION", "E_FORBIDDEN", "E_INTERNAL"),
                List.of("{}", "{\"archived\":\"hide\",\"limit\":20}"), "project", false));
        list.add(op("project.get",
                "按 projectId 读取项目详情。",
                obj(props("projectId", string()), List.of("projectId")),
                projectView(),
                "READ", List.of("project:read"), true, 5000L,
                List.of("E_VALIDATION", "E_PROJECT_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{\"projectId\":\"t_example\"}"), "project", false));
        list.add(op("project.create",
                "在当前 Principal 的 Workspace 下创建项目（Task 文件夹）。",
                obj(props(
                        "title", string(1, 200),
                        "description", nullableString(0, 8000),
                        "instructions", nullableString(0, 8000)), List.of("title")),
                projectView(),
                "WRITE", List.of("project:create"), false, 10000L,
                List.of("E_VALIDATION", "E_FORBIDDEN", "E_INTERNAL"),
                List.of("{\"title\":\"示例项目\"}",
                        "{\"title\":\"示例项目\",\"description\":\"可选描述\"}"), "project", false));
        list.add(op("session.list",
                "列出会话，按 lastActiveAt 降序、sessionId 升序。",
                obj(props(
                        "projectId", nullableString(),
                        "cursor", nullableString(),
                        "limit", nullableInteger(1, 100)), List.of()),
                page(sessionView()),
                "READ", List.of("session:read"), true, 5000L,
                List.of("E_VALIDATION", "E_PROJECT_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{}", "{\"projectId\":\"t_example\",\"limit\":20}"), "session", false));
        list.add(op("session.get",
                "按 sessionId 读取会话视图（状态、标题、已读、最近轮次摘要）。",
                obj(props("sessionId", string()), List.of("sessionId")),
                sessionView(),
                "READ", List.of("session:read"), true, 5000L,
                List.of("E_VALIDATION", "E_SESSION_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{\"sessionId\":\"s_example\"}"), "session", false));
        list.add(op("session.create",
                "在项目下创建 WORKER 会话，父会话为当前 Principal 的 MAIN。",
                obj(props("projectId", string(), "title", nullableString(0, 200)),
                        List.of("projectId")),
                sessionView(),
                "WRITE", List.of("session:create"), false, 10000L,
                List.of("E_VALIDATION", "E_PROJECT_NOT_FOUND", "E_PROJECT_ARCHIVED", "E_FORBIDDEN"),
                List.of("{\"projectId\":\"t_example\"}",
                        "{\"projectId\":\"t_example\",\"title\":\"排查登录回归\"}"),
                "session", false));
        list.add(op("session.message.append",
                "向会话追加用户消息并异步启动 DSH 轮次；终态通过事件流 turn.ended 交付。",
                obj(props("sessionId", string(), "message", string(1, 32768),
                        "requestId", string(1, 128)), List.of("sessionId", "message", "requestId")),
                obj(props(
                        "accepted", bool(), "sessionId", string(), "turnId", string(),
                        "messageId", string(), "requestId", string()),
                        List.of("accepted", "sessionId", "turnId", "messageId", "requestId")),
                "EXECUTE", List.of("session:message"), true, 15000L,
                List.of("E_VALIDATION", "E_SESSION_NOT_FOUND", "E_PROJECT_NOT_FOUND",
                        "E_SESSION_ENDED", "E_SESSION_BUSY", "E_PROJECT_ARCHIVED",
                        "E_UNAVAILABLE", "E_CONFLICT", "E_FORBIDDEN"),
                List.of("{\"sessionId\":\"s_example\",\"message\":\"请检查登录回归\","
                        + "\"requestId\":\"req-001\"}"),
                "session", true));
        list.add(op("session.rename",
                "设置会话标题（持久化，不改变 DSH 正文）。",
                obj(props("sessionId", string(), "title", string(1, 200)),
                        List.of("sessionId", "title")),
                sessionView(),
                "WRITE", List.of("session:control"), true, 5000L,
                List.of("E_VALIDATION", "E_SESSION_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{\"sessionId\":\"s_example\",\"title\":\"新标题\"}"),
                "session", false));
        list.add(op("session.markRead",
                "推进会话已读游标；只增不减，省略 upToSequence 时推进到最新非 session.read 事件（显式值也只 clamp 到该上界）。",
                obj(props("sessionId", string(), "upToSequence", nullableInteger(0, Long.MAX_VALUE)),
                        List.of("sessionId")),
                sessionView(),
                "WRITE", List.of("session:read"), true, 5000L,
                List.of("E_VALIDATION", "E_SESSION_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{\"sessionId\":\"s_example\"}",
                        "{\"sessionId\":\"s_example\",\"upToSequence\":42}"),
                "session", false));
        list.add(op("session.cancel",
                "停止会话当前在途轮次（不结束会话）；无在途轮次时幂等返回 cancelled=false。",
                obj(props("sessionId", string(), "reason", nullableString(0, 500)),
                        List.of("sessionId")),
                obj(props("accepted", bool(), "sessionId", string(), "cancelled", bool(),
                        "activeTurnId", nullableString()), List.of("accepted", "sessionId", "cancelled")),
                "EXECUTE", List.of("session:control"), true, 15000L,
                List.of("E_VALIDATION", "E_SESSION_NOT_FOUND", "E_UNAVAILABLE", "E_FORBIDDEN"),
                List.of("{\"sessionId\":\"s_example\"}",
                        "{\"sessionId\":\"s_example\",\"reason\":\"用户停止\"}"),
                "session", true));
        list.add(op("session.events.subscribe",
                "校验会话可观察性并返回事件流描述；实际订阅用 Gateway SSE 与 streamId。",
                obj(props("sessionId", string(), "sinceSequence", nullableInteger(0, Long.MAX_VALUE)),
                        List.of("sessionId")),
                obj(props("streamId", string(), "sessionId", string(),
                        "sinceSequence", integer(0, Long.MAX_VALUE),
                        "latestSequence", integer(0, Long.MAX_VALUE), "replayable", bool()),
                        List.of("streamId", "sessionId", "sinceSequence", "latestSequence", "replayable")),
                "READ", List.of("session:observe"), true, 5000L,
                List.of("E_VALIDATION", "E_SESSION_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{\"sessionId\":\"s_example\"}",
                        "{\"sessionId\":\"s_example\",\"sinceSequence\":0}"),
                "session", false));
        list.add(op("todo.list",
                "列出当前实例创建的待办（Attention producer=moss.project-agent, kind=TODO）。",
                obj(props("projectId", nullableString(), "sessionId", nullableString(),
                        "state", nullableEnumOf("OPEN", "RESOLVED", "EXPIRED", "CANCELLED", "all"),
                        "cursor", nullableString(), "limit", nullableInteger(1, 100)), List.of()),
                page(todoView()),
                "READ", List.of("todo:read"), true, 5000L,
                List.of("E_VALIDATION", "E_PROJECT_NOT_FOUND", "E_SESSION_NOT_FOUND", "E_FORBIDDEN"),
                List.of("{}", "{\"projectId\":\"t_example\",\"state\":\"OPEN\"}"),
                "todo", false));
        list.add(op("todo.create",
                "创建待办（映射 AttentionService.emit，producer=moss.project-agent, kind=TODO）。",
                obj(props(
                        "projectId", nullableString(), "sessionId", nullableString(),
                        "title", string(1, 200), "body", nullableString(0, 4000),
                        "payload", nullableObject(), "actions", nullableArray(),
                        "dismissible", nullableBool(), "dedupeKey", nullableString(0, 200),
                        "expiresAt", nullableString()), List.of("title")),
                todoView(),
                "WRITE", List.of("todo:create"), false, 10000L,
                List.of("E_VALIDATION", "E_PROJECT_NOT_FOUND", "E_SESSION_NOT_FOUND",
                        "E_FORBIDDEN", "E_INTERNAL"),
                List.of("{\"projectId\":\"t_example\",\"title\":\"确认发布范围\"}"),
                "todo", false));
        list.add(op("todo.update",
                "把 OPEN 待办迁移到 RESOLVED 或 CANCELLED。",
                obj(props("todoId", string(),
                        "state", enumOf("RESOLVED", "CANCELLED"),
                        "reason", nullableString(0, 500)), List.of("todoId", "state")),
                todoView(),
                "WRITE", List.of("todo:update"), false, 10000L,
                List.of("E_VALIDATION", "E_TODO_NOT_FOUND", "E_TODO_NOT_OPEN", "E_FORBIDDEN"),
                List.of("{\"todoId\":\"att_example\",\"state\":\"RESOLVED\"}"),
                "todo", false));
        return List.copyOf(list);
    }

    private static Descriptor op(String name, String description, Map<String, Object> input,
                                 Map<String, Object> output, String sideEffect,
                                 List<String> requiredActions, boolean idempotent, long timeoutMs,
                                 List<String> errors, List<String> examples,
                                 String domain, boolean async) {
        LinkedHashMap<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("domain", domain);
        metadata.put("async", async);
        return new Descriptor(name, "v1", description, input, output, sideEffect,
                requiredActions, idempotent, timeoutMs, errors, examples, metadata);
    }

    private static Map<String, Object> projectView() {
        return obj(props(
                "projectId", string(), "title", string(), "description", nullableString(),
                "instructions", nullableString(), "relativePath", string(),
                "archived", bool(), "createdAt", string(), "updatedAt", string(),
                "archivedAt", nullableString(), "nodeId", string()),
                List.of("projectId", "title", "relativePath", "archived", "createdAt", "updatedAt"));
    }

    private static Map<String, Object> sessionView() {
        return obj(props(
                "sessionId", string(), "projectId", nullableString(),
                "parentSessionId", nullableString(), "role", enumOf("MAIN", "WORKER"),
                "status", enumOf("ACTIVE", "IDLE", "DORMANT", "ENDED"),
                "title", nullableString(), "subagentLabel", nullableString(),
                "nodeId", string(), "resumable", bool(), "running", bool(),
                "lastActiveAt", string(), "lastEventSequence", integer(0, Long.MAX_VALUE),
                "lastReadSequence", integer(0, Long.MAX_VALUE), "unread", bool(),
                "lastTurn", nullableObject()),
                List.of("sessionId", "role", "status", "resumable", "running",
                        "lastActiveAt", "lastEventSequence", "lastReadSequence", "unread"));
    }

    private static Map<String, Object> todoView() {
        return obj(props(
                "todoId", string(), "projectId", nullableString(), "sessionId", nullableString(),
                "producer", string(), "kind", string(),
                "state", enumOf("OPEN", "RESOLVED", "EXPIRED", "CANCELLED"),
                "title", string(), "body", nullableString(), "payload", nullableObject(),
                "actions", nullableArray(), "dismissible", bool(),
                "dedupeKey", nullableString(), "expiresAt", nullableString(),
                "createdAt", string(), "updatedAt", string(),
                "resolvedAt", nullableString(), "resolvedBy", nullableString(),
                "assignmentId", nullableString()),
                List.of("todoId", "producer", "kind", "state", "title", "dismissible",
                        "createdAt", "updatedAt"));
    }

    private static Map<String, Object> page(Map<String, Object> item) {
        LinkedHashMap<String, Object> properties = new LinkedHashMap<>();
        LinkedHashMap<String, Object> array = new LinkedHashMap<>();
        array.put("type", "array");
        array.put("items", item);
        properties.put("items", array);
        properties.put("nextCursor", nullableString());
        return obj(properties, List.of("items", "nextCursor"));
    }

    private static Map<String, Object> obj(Map<String, Object> properties, List<String> required) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        schema.put("additionalProperties", false);
        return schema;
    }

    private static Map<String, Object> props(Object... pairs) {
        LinkedHashMap<String, Object> properties = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            properties.put((String) pairs[i], pairs[i + 1]);
        }
        return properties;
    }

    private static Map<String, Object> string() {
        return stringSchema("string", null, null);
    }

    private static Map<String, Object> string(int minLength, int maxLength) {
        return stringSchema("string", minLength, maxLength);
    }

    private static Map<String, Object> nullableString() {
        return stringSchema(List.of("string", "null"), null, null);
    }

    private static Map<String, Object> nullableString(int minLength, Integer maxLength) {
        return stringSchema(List.of("string", "null"),
                minLength > 0 ? minLength : null, maxLength);
    }

    private static Map<String, Object> stringSchema(Object type, Integer minLength,
                                                    Integer maxLength) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", type);
        if (minLength != null) {
            schema.put("minLength", minLength);
        }
        if (maxLength != null) {
            schema.put("maxLength", maxLength);
        }
        return schema;
    }

    private static Map<String, Object> bool() {
        return Map.of("type", "boolean");
    }

    private static Map<String, Object> nullableBool() {
        return Map.of("type", List.of("boolean", "null"));
    }

    private static Map<String, Object> integer(long min, long max) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "integer");
        schema.put("minimum", min);
        if (max != Long.MAX_VALUE) {
            schema.put("maximum", max);
        }
        return schema;
    }

    private static Map<String, Object> nullableInteger(long min, long max) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", List.of("integer", "null"));
        schema.put("minimum", min);
        if (max != Long.MAX_VALUE) {
            schema.put("maximum", max);
        }
        return schema;
    }

    private static Map<String, Object> nullableObject() {
        return Map.of("type", List.of("object", "null"));
    }

    private static Map<String, Object> nullableArray() {
        return Map.of("type", List.of("array", "null"));
    }

    private static Map<String, Object> enumOf(String... values) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "string");
        schema.put("enum", List.of(values));
        return schema;
    }

    private static Map<String, Object> nullableEnumOf(String... values) {
        LinkedHashMap<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", List.of("string", "null"));
        List<String> enumValues = new java.util.ArrayList<>(List.of(values));
        enumValues.add(null);
        schema.put("enum", enumValues);
        return schema;
    }
}
