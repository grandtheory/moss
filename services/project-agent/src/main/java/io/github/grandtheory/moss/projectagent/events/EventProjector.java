package io.github.grandtheory.moss.projectagent.events;

import java.nio.charset.StandardCharsets;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.projectagent.api.ApiViews;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;

/** 把持久化的 SessionEvent 投影为契约 §5.2 的 Gateway 事件。 */
public final class EventProjector {

    public record WireEvent(
            String eventId,
            String streamId,
            long sequence,
            String commandId,
            String correlationId,
            String type,
            String occurredAt,
            Map<String, Object> payload) {

        public Map<String, Object> envelope() {
            LinkedHashMap<String, Object> envelope = new LinkedHashMap<>();
            envelope.put("eventId", eventId);
            envelope.put("sessionId", streamId.startsWith("session:")
                    ? streamId.substring("session:".length()) : streamId);
            envelope.put("sequence", sequence);
            envelope.put("type", type);
            envelope.put("occurredAt", occurredAt);
            envelope.put("payload", payload);
            return envelope;
        }
    }

    private static final Set<String> APPROVAL_KINDS = Set.of(
            "APPROVAL", "TOOL_APPROVAL", "ASK_QUESTION");
    public static final String PRODUCER = "moss.project-agent";
    public static final String TODO_KIND = "TODO";

    private final AttentionService attention;
    private final Principal principal;
    private final String sessionTaskId;

    public EventProjector(AttentionService attention, Principal principal) {
        this.attention = attention;
        this.principal = principal;
        this.sessionTaskId = null;
    }

    public Optional<WireEvent> project(SessionEvent event) {
        Map<String, Object> raw = ApiViews.payloadOf(event);
        LinkedHashMap<String, Object> payload = new LinkedHashMap<>(raw);
        String commandId = removeString(payload, "commandId");
        String correlationId = removeString(payload, "correlationId");
        String type;
        Map<String, Object> inner;
        switch (event.type()) {
            case WORKER_CREATED -> {
                type = "session.created";
                inner = pick(payload, "projectId", "title", "role");
                if (inner.get("role") == null) {
                    inner.put("role", "WORKER");
                }
            }
            case SESSION_TITLE_CHANGED -> {
                type = "session.title.changed";
                inner = pick(payload, "title", "previousTitle");
            }
            case SESSION_READ_MARKED -> {
                type = "session.read";
                inner = pick(payload, "lastReadSequence");
            }
            case SESSION_ENDED -> {
                type = "session.ended";
                inner = pick(payload, "reason");
            }
            case SESSION_DISPOSED -> {
                type = "session.disposed";
                inner = pick(payload, "reason");
            }
            case MESSAGE_APPENDED -> {
                type = "message.appended";
                inner = pick(payload, "messageId", "requestId", "turnId", "text");
            }
            case TURN_STARTED -> {
                type = "turn.started";
                inner = pick(payload, "turnId", "requestId", "messageId");
            }
            case TURN_ENDED -> {
                type = "turn.ended";
                inner = turnEnded(payload);
            }
            case TOOL_CALLED -> {
                type = "tool.called";
                inner = pick(payload, "turnId", "callId", "toolName");
            }
            case TOOL_RESULT -> {
                type = "tool.result";
                inner = pick(payload, "turnId", "callId", "toolName", "status", "preview");
            }
            case ARTIFACT_CREATED -> {
                type = "artifact.created";
                inner = pick(payload, "turnId", "path");
            }
            case ATTENTION_CREATED, ATTENTION_RESOLVED, ATTENTION_CANCELLED, ATTENTION_EXPIRED -> {
                Optional<WireEvent> attentionEvent = projectAttention(event, payload, commandId,
                        correlationId);
                return attentionEvent;
            }
            default -> {
                return Optional.empty();
            }
        }
        return Optional.of(new WireEvent(event.eventId(), "session:" + event.sessionId(),
                event.seq(), commandId, correlationId, type,
                event.occurredAt().toString(), inner));
    }

    private Optional<WireEvent> projectAttention(SessionEvent event, Map<String, Object> payload,
                                                 String commandId, String correlationId) {
        String producer = string(payload.get("producer"));
        String kind = string(payload.get("kind"));
        if (producer == null || kind == null) {
            return Optional.empty();
        }
        String state = switch (event.type()) {
            case ATTENTION_CREATED -> "OPEN";
            case ATTENTION_RESOLVED -> "RESOLVED";
            case ATTENTION_CANCELLED -> "CANCELLED";
            case ATTENTION_EXPIRED -> "EXPIRED";
            default -> "OPEN";
        };
        if (PRODUCER.equals(producer) && TODO_KIND.equals(kind)) {
            String suffix = switch (event.type()) {
                case ATTENTION_CREATED -> "created";
                case ATTENTION_RESOLVED -> "resolved";
                case ATTENTION_CANCELLED -> "cancelled";
                default -> "expired";
            };
            String attentionId = string(payload.get("attentionId"));
            Map<String, Object> todoView = resolveTodo(attentionId, payload, state);
            if (todoView == null) {
                return Optional.empty();
            }
            LinkedHashMap<String, Object> inner = new LinkedHashMap<>();
            inner.put("todo", todoView);
            return Optional.of(new WireEvent(event.eventId(), "session:" + event.sessionId(),
                    event.seq(), commandId, correlationId, "todo." + suffix,
                    event.occurredAt().toString(), inner));
        }
        if (APPROVAL_KINDS.contains(kind)) {
            String suffix = switch (event.type()) {
                case ATTENTION_CREATED -> "requested";
                case ATTENTION_RESOLVED -> "resolved";
                case ATTENTION_CANCELLED -> "cancelled";
                default -> null;
            };
            if (suffix == null) {
                return Optional.empty();
            }
            AttentionItem item = resolveAttentionItem(payload);
            LinkedHashMap<String, Object> inner = new LinkedHashMap<>();
            inner.put("attentionId", payload.get("attentionId"));
            inner.put("projectId", item != null ? item.taskId() : payload.get("taskId"));
            inner.put("producer", producer);
            inner.put("kind", kind);
            inner.put("title", item != null ? item.title() : payload.get("title"));
            inner.put("state", state);
            return Optional.of(new WireEvent(event.eventId(), "session:" + event.sessionId(),
                    event.seq(), commandId, correlationId, "approval." + suffix,
                    event.occurredAt().toString(), inner));
        }
        return Optional.empty();
    }

    private AttentionItem resolveAttentionItem(Map<String, Object> payload) {
        String attentionId = string(payload.get("attentionId"));
        if (attention == null || principal == null || attentionId == null) {
            return null;
        }
        try {
            return attention.peek(principal, attentionId).orElse(null);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    private Map<String, Object> resolveTodo(String attentionId, Map<String, Object> payload,
                                            String state) {
        if (attention != null && principal != null && attentionId != null) {
            try {
                AttentionItem item = attention.peek(principal, attentionId).orElse(null);
                if (item != null) {
                    return ApiViews.todo(item);
                }
            } catch (RuntimeException ignored) {
                // 事项缺失时仍返回最小 TodoView，避免事件丢失。
            }
        }
        if (attentionId == null) {
            return null;
        }
        LinkedHashMap<String, Object> minimal = new LinkedHashMap<>();
        minimal.put("todoId", attentionId);
        minimal.put("projectId", payload.get("taskId"));
        minimal.put("sessionId", payload.get("sessionId"));
        minimal.put("producer", PRODUCER);
        minimal.put("kind", TODO_KIND);
        minimal.put("state", state);
        minimal.put("title", "");
        minimal.put("body", null);
        minimal.put("payload", null);
        minimal.put("actions", List.of());
        minimal.put("dismissible", true);
        minimal.put("dedupeKey", null);
        minimal.put("expiresAt", null);
        minimal.put("createdAt", null);
        minimal.put("updatedAt", null);
        minimal.put("resolvedAt", null);
        minimal.put("resolvedBy", null);
        minimal.put("assignmentId", null);
        return minimal;
    }

    private static Map<String, Object> turnEnded(Map<String, Object> raw) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        String status = string(raw.get("status"));
        if (status == null) {
            Map<String, Object> reason = mapOf(raw.get("reason"));
            String kind = reason == null ? "" : String.valueOf(reason.get("kind"));
            if ("aborted".equals(kind)) {
                Map<String, Object> cause = mapOf(reason.get("reason"));
                String causeKind = cause == null ? "" : String.valueOf(cause.get("kind"));
                status = "user".equals(causeKind) ? "STOPPED" : "ABORTED";
            } else {
                status = switch (kind) {
                    case "", "completed" -> "FINISHED";
                    case "interrupted" -> "INTERRUPTED";
                    case "blocked", "max-tokens", "forked" -> "ABORTED";
                    default -> "FAILED";
                };
            }
        }
        String finalText = string(raw.get("finalText"));
        if (finalText == null) {
            finalText = string(raw.get("lastAssistantMessage"));
        }
        if (finalText == null) {
            finalText = "";
        }
        boolean truncated = Boolean.TRUE.equals(raw.get("finalTextTruncated"));
        if (finalText.getBytes(StandardCharsets.UTF_8).length > 32 * 1024) {
            finalText = truncateUtf8(finalText, 32 * 1024);
            truncated = true;
        }
        String error = string(raw.get("error"));
        if (error == null) {
            Map<String, Object> reason = mapOf(raw.get("reason"));
            if (reason != null) {
                Map<String, Object> nested = mapOf(reason.get("error"));
                error = nested == null ? string(reason.get("message"))
                        : string(nested.get("message"));
            }
        }
        if (error != null) {
            error = io.github.grandtheory.moss.projectagent.api.PathSanitizer.sanitize(error);
            if (error.getBytes(StandardCharsets.UTF_8).length > 4 * 1024) {
                error = truncateUtf8(error, 4 * 1024);
            }
        }
        String turnId = string(raw.get("turnId"));
        if (turnId == null && raw.get("turn") != null) {
            turnId = "turn-" + raw.get("turn");
        }
        out.put("turnId", turnId);
        out.put("requestId", string(raw.get("requestId")));
        out.put("messageId", string(raw.get("messageId")));
        out.put("status", status);
        out.put("finalText", finalText);
        out.put("finalTextTruncated", truncated);
        out.put("error", error);
        Object usage = raw.get("usage");
        if (usage instanceof Map<?, ?> usageMap) {
            LinkedHashMap<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("inputTokens", number(usageMap.get("inputTokens")));
            normalized.put("outputTokens", number(usageMap.get("outputTokens")));
            out.put("usage", normalized);
        } else {
            LinkedHashMap<String, Object> normalized = new LinkedHashMap<>();
            normalized.put("inputTokens", 0L);
            normalized.put("outputTokens", 0L);
            out.put("usage", normalized);
        }
        return out;
    }

    private static String truncateUtf8(String text, int maxBytes) {
        int bytes = 0;
        int index = 0;
        while (index < text.length()) {
            int codePoint = text.codePointAt(index);
            int size = new String(Character.toChars(codePoint))
                    .getBytes(StandardCharsets.UTF_8).length;
            if (bytes + size > maxBytes) {
                break;
            }
            bytes += size;
            index += Character.charCount(codePoint);
        }
        return text.substring(0, index);
    }

    private static long number(Object value) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return 0L;
            }
        }
        return 0L;
    }

    private static Map<String, Object> pick(Map<String, Object> source, String... keys) {
        LinkedHashMap<String, Object> out = new LinkedHashMap<>();
        for (String key : keys) {
            out.put(key, source.get(key));
        }
        return out;
    }

    private static String removeString(Map<String, Object> map, String key) {
        Object value = map.remove(key);
        return value == null ? null : String.valueOf(value);
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }
}
