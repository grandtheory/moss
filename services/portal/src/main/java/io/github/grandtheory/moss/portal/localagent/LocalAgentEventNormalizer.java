package io.github.grandtheory.moss.portal.localagent;

import java.util.LinkedHashMap;
import java.util.Map;

import cn.grandtheory.lattice.sdk.model.AgentEvent;

/** 把 Lattice AgentEvent 归一化为浏览器安全事件：只保留界面所需字段。 */
public final class LocalAgentEventNormalizer {

    private static final int MAX_TYPE_LENGTH = 100;

    public record NormalizedEvent(String eventId, String streamId, long sequence,
                                  String type, String occurredAt,
                                  Map<String, Object> payload) {
    }

    public NormalizedEvent normalize(AgentEvent event) {
        Map<String, Object> envelope = event.payload();
        String type = string(envelope.get("type"));
        if (type == null || type.isBlank()) {
            type = "unknown";
        } else if (type.length() > MAX_TYPE_LENGTH) {
            type = type.substring(0, MAX_TYPE_LENGTH);
        }
        String occurredAt = string(envelope.get("occurredAt"));
        if (occurredAt == null && event.receivedAt() != null) {
            occurredAt = event.receivedAt().toString();
        }
        Map<String, Object> inner = map(envelope.get("payload"));
        Map<String, Object> payload = switch (type) {
            case "message.appended" -> pick(inner, "text");
            case "turn.started", "session.created", "session.read",
                    "session.ended", "session.disposed" -> Map.of();
            case "turn.ended" -> turnEnded(inner);
            case "tool.called" -> pick(inner, "toolName");
            case "tool.result" -> pick(inner, "toolName", "status");
            case "artifact.created" -> artifactPath(inner);
            case "session.title.changed" -> pick(inner, "title");
            case "todo.created", "todo.resolved", "todo.cancelled", "todo.expired" ->
                    todoPick(inner);
            case "approval.requested", "approval.resolved", "approval.cancelled" ->
                    pick(inner, "title");
            default -> Map.of();
        };
        return new NormalizedEvent(event.eventId(), event.streamId(), event.sequence(),
                type, occurredAt, payload);
    }

    private static Map<String, Object> turnEnded(Map<String, Object> inner) {
        Map<String, Object> out = new LinkedHashMap<>();
        copyString(inner, out, "status");
        copyString(inner, out, "finalText");
        if (inner.get("finalTextTruncated") instanceof Boolean truncated) {
            out.put("finalTextTruncated", truncated);
        }
        copyString(inner, out, "error");
        return out;
    }

    private static Map<String, Object> artifactPath(Map<String, Object> inner) {
        String path = string(inner == null ? null : inner.get("path"));
        if (!safeRelativePath(path)) {
            return Map.of();
        }
        return Map.of("path", path);
    }

    private static boolean safeRelativePath(String path) {
        if (path == null || path.isBlank() || path.length() > 500) {
            return false;
        }
        if (path.startsWith("/") || path.startsWith("\\")
                || path.matches("^[A-Za-z]:.*")) {
            return false;
        }
        for (int i = 0; i < path.length(); i++) {
            char ch = path.charAt(i);
            if (ch < 0x20 || ch == 0x7f) {
                return false;
            }
        }
        for (String segment : path.split("[/\\\\]", -1)) {
            if ("..".equals(segment)) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, Object> todoPick(Map<String, Object> inner) {
        Map<String, Object> todo = map(inner.get("todo"));
        if (todo == null) {
            return Map.of();
        }
        return pick(todo, "title");
    }

    private static Map<String, Object> pick(Map<String, Object> source, String... keys) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : keys) {
            copyString(source, out, key);
        }
        return out;
    }

    private static void copyString(Map<String, Object> source, Map<String, Object> target,
                                   String key) {
        if (source == null) {
            return;
        }
        String value = string(source.get(key));
        if (value != null) {
            target.put(key, value);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> map(Object value) {
        if (!(value instanceof Map<?, ?> raw)) {
            return Map.of();
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : raw.entrySet()) {
            if (entry.getKey() instanceof String key) {
                out.put(key, entry.getValue());
            }
        }
        return out;
    }

    private static String string(Object value) {
        return value instanceof String text ? text : null;
    }
}
