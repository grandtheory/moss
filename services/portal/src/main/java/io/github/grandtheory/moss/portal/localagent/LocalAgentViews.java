package io.github.grandtheory.moss.portal.localagent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** BFF 响应投影记录；只暴露界面所需字段，不透传内部/敏感字段。 */
public final class LocalAgentViews {

    private LocalAgentViews() {
    }

    public record AgentSummary(String agentId, String agentName, String status) {
    }

    public record ProjectSummary(String agentId, String agentName, String projectId,
                                 String title, boolean archived, String updatedAt) {
    }

    public record ProjectsResponse(boolean enabled, List<AgentSummary> agents,
                                   List<ProjectSummary> projects) {
    }

    public record Capabilities(boolean available, List<String> items) {
    }

    public record AgentInfoResponse(String agentId, String agentName, String status,
                                    Capabilities capabilities) {
    }

    public record ProjectDto(String projectId, String title, String description,
                             boolean archived, String createdAt, String updatedAt,
                             String archivedAt) {
    }

    public record LastTurn(String turnId, String status, String finalTextPreview,
                           String error, String endedAt) {
    }

    public record SessionDto(String sessionId, String projectId, String role, String status,
                             String title, boolean running, String lastActiveAt,
                             LastTurn lastTurn) {
    }

    public record TodoDto(String todoId, String projectId, String sessionId, String state,
                          String title, String body, String createdAt) {
    }

    public record ProjectDetailResponse(AgentSummary agent, ProjectDto project) {
    }

    public record SessionDetailResponse(AgentSummary agent, SessionDto session) {
    }

    public record Page<T>(List<T> items, String nextCursor) {
    }

    static ProjectSummary projectSummary(String agentId, String agentName, Map<String, Object> raw) {
        return new ProjectSummary(agentId, agentName,
                requiredString(raw, "projectId"),
                stringOrEmpty(raw, "title"),
                bool(raw, "archived"),
                string(raw, "updatedAt"));
    }

    static ProjectDto project(Map<String, Object> raw) {
        return new ProjectDto(
                requiredString(raw, "projectId"),
                stringOrEmpty(raw, "title"),
                string(raw, "description"),
                bool(raw, "archived"),
                string(raw, "createdAt"),
                string(raw, "updatedAt"),
                string(raw, "archivedAt"));
    }

    static SessionDto session(Map<String, Object> raw) {
        Map<String, Object> lastTurn = map(raw.get("lastTurn"));
        LastTurn turn = lastTurn == null ? null : new LastTurn(
                string(lastTurn, "turnId"),
                string(lastTurn, "status"),
                string(lastTurn, "finalTextPreview"),
                string(lastTurn, "error"),
                string(lastTurn, "endedAt"));
        return new SessionDto(
                requiredString(raw, "sessionId"),
                string(raw, "projectId"),
                stringOrEmpty(raw, "role"),
                stringOrEmpty(raw, "status"),
                string(raw, "title"),
                bool(raw, "running"),
                string(raw, "lastActiveAt"),
                turn);
    }

    static TodoDto todo(Map<String, Object> raw) {
        return new TodoDto(
                requiredString(raw, "todoId"),
                string(raw, "projectId"),
                string(raw, "sessionId"),
                stringOrEmpty(raw, "state"),
                stringOrEmpty(raw, "title"),
                string(raw, "body"),
                string(raw, "createdAt"));
    }

    static List<Map<String, Object>> list(Map<String, Object> payload, String field) {
        Object value = payload.get(field);
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add(stringKeyed(map));
            }
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            return null;
        }
        return stringKeyed(raw);
    }

    static Map<String, Object> stringKeyed(Map<?, ?> raw) {
        Map<String, Object> out = new java.util.LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String key) {
                out.put(key, entry.getValue());
            }
        }
        return out;
    }

    static String requiredString(Map<String, Object> map, String key) {
        String value = string(map, key);
        if (value == null || value.isBlank()) {
            throw new LocalAgentException(LocalAgentErrorCode.PROTOCOL,
                    "本地 Agent 响应缺少必要字段");
        }
        return value;
    }

    static String string(Map<String, Object> map, String key) {
        Object value = map == null ? null : map.get(key);
        return value instanceof String text ? text : null;
    }

    static String stringOrEmpty(Map<String, Object> map, String key) {
        String value = string(map, key);
        return value == null ? "" : value;
    }

    static boolean bool(Map<String, Object> map, String key) {
        return map != null && map.get(key) instanceof Boolean value && value;
    }
}
