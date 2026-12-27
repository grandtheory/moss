package io.github.grandtheory.moss.projectagent.api;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.Task;

/** 契约 §4.1 视图投影：ProjectView / SessionView / TodoView。 */
public final class ApiViews {

    private ApiViews() {
    }

    public static Map<String, Object> project(Task task) {
        LinkedHashMap<String, Object> view = new LinkedHashMap<>();
        view.put("projectId", task.taskId());
        view.put("title", task.title());
        view.put("description", task.description());
        view.put("instructions", task.instructions());
        view.put("relativePath", task.relativePath());
        view.put("archived", task.archived());
        view.put("createdAt", task.createdAt().toString());
        view.put("updatedAt", task.updatedAt().toString());
        view.put("archivedAt", task.archivedAt() == null ? null : task.archivedAt().toString());
        view.put("nodeId", task.nodeId());
        return view;
    }

    public static Map<String, Object> session(Session session, WorkbenchEventService events,
                                              boolean running) {
        LinkedHashMap<String, Object> view = new LinkedHashMap<>();
        long latestSeq = events.latestSeq(session.sessionId());
        long lastRead = session.lastReadSeq();
        boolean unread = computeUnread(session.sessionId(), lastRead, events);
        view.put("sessionId", session.sessionId());
        view.put("projectId", session.taskId());
        view.put("parentSessionId", session.parentSessionId());
        view.put("role", session.role().name());
        view.put("status", session.status().name());
        view.put("title", session.title());
        view.put("subagentLabel", session.subagentLabel());
        view.put("nodeId", session.nodeId());
        view.put("resumable", session.resumable());
        view.put("running", running);
        view.put("lastActiveAt", session.lastActiveAt().toString());
        view.put("lastEventSequence", latestSeq);
        view.put("lastReadSequence", lastRead);
        view.put("unread", unread);
        Optional<SessionEvent> ended = events.latestOfType(
                session.sessionId(), SessionEventType.TURN_ENDED);
        view.put("lastTurn", ended.map(ApiViews::lastTurn).orElse(null));
        return view;
    }

    private static boolean computeUnread(String sessionId, long lastReadSeq,
                                         WorkbenchEventService events) {
        long cursor = lastReadSeq;
        while (true) {
            java.util.List<SessionEvent> batch = events.listAfter(sessionId, cursor, 500);
            if (batch.isEmpty()) {
                return false;
            }
            for (SessionEvent event : batch) {
                if (event.type() != SessionEventType.SESSION_READ_MARKED) {
                    return true;
                }
                cursor = event.seq();
            }
            if (batch.size() < 500) {
                return false;
            }
        }
    }

    private static Map<String, Object> lastTurn(SessionEvent event) {
        Map<String, Object> payload = payloadOf(event);
        String status = string(payload.get("status"));
        if (status == null) {
            Map<String, Object> reason = mapOf(payload.get("reason"));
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
        String finalText = string(payload.get("finalText"));
        if (finalText == null) {
            finalText = string(payload.get("lastAssistantMessage"));
        }
        String error = string(payload.get("error"));
        if (error == null) {
            Map<String, Object> reason = mapOf(payload.get("reason"));
            if (reason != null) {
                Map<String, Object> nested = mapOf(reason.get("error"));
                error = nested == null ? string(reason.get("message"))
                        : string(nested.get("message"));
            }
        }
        String turnId = string(payload.get("turnId"));
        if (turnId == null && payload.get("turn") != null) {
            turnId = "turn-" + payload.get("turn");
        }
        LinkedHashMap<String, Object> turn = new LinkedHashMap<>();
        turn.put("turnId", turnId);
        turn.put("status", status);
        turn.put("finalTextPreview", preview(finalText, 500));
        turn.put("error", error);
        turn.put("endedAt", event.occurredAt().toString());
        return turn;
    }

    public static Map<String, Object> todo(AttentionItem item) {
        LinkedHashMap<String, Object> view = new LinkedHashMap<>();
        view.put("todoId", item.attentionId());
        view.put("projectId", item.taskId());
        view.put("sessionId", item.sessionId());
        view.put("producer", item.producer());
        view.put("kind", item.kind());
        view.put("state", item.state().name());
        view.put("title", item.title());
        view.put("body", item.body());
        view.put("payload", JsonSupport.parseValueOrNull(item.payload()));
        view.put("actions", JsonSupport.parseValueOrNull(item.actions()));
        view.put("dismissible", item.dismissible());
        view.put("dedupeKey", item.dedupeKey());
        view.put("expiresAt", item.expiresAt() == null ? null : item.expiresAt().toString());
        view.put("createdAt", item.createdAt().toString());
        view.put("updatedAt", item.updatedAt().toString());
        view.put("resolvedAt", item.resolvedAt() == null ? null : item.resolvedAt().toString());
        view.put("resolvedBy", item.resolvedBy());
        view.put("assignmentId", item.assignmentId());
        return view;
    }

    public static Map<String, Object> payloadOf(SessionEvent event) {
        Map<String, Object> payload = JsonSupport.parseObject(event.payload());
        return payload == null ? Map.of() : payload;
    }

    private static String preview(String text, int maxCodePoints) {
        if (text == null) {
            return null;
        }
        if (text.codePointCount(0, text.length()) <= maxCodePoints) {
            return text;
        }
        int end = text.offsetByCodePoints(0, maxCodePoints);
        return text.substring(0, end);
    }

    private static String string(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : null;
    }
}
