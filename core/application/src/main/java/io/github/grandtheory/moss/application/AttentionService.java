package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.List;

import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionKind;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.Task;

/** 决策收件箱：幂等创建、处理、审计事件。 */
public final class AttentionService {

    private final AttentionStore items;
    private final SessionEventStore events;
    private final TaskStore tasks;
    private final SessionStore sessions;
    private final IdGenerator ids;
    private final Clock clock;

    public AttentionService(AttentionStore items, SessionEventStore events,
                            IdGenerator ids, Clock clock) {
        this(items, events, null, null, ids, clock);
    }

    public AttentionService(AttentionStore items, SessionEventStore events,
                            TaskStore tasks, SessionStore sessions,
                            IdGenerator ids, Clock clock) {
        this.items = items;
        this.events = events;
        this.tasks = tasks;
        this.sessions = sessions;
        this.ids = ids;
        this.clock = clock;
    }

    public AttentionItem open(Principal principal, String taskId, String sessionId,
                              AttentionKind kind, String title, String body,
                              String evidence, String actions, String dedupeKey) {
        validate(principal, taskId, sessionId);
        Instant now = clock.now();
        String attentionId = ids.next("att_");
        AttentionItem item = items.create(new AttentionItem(
                attentionId, principal.tenantId(), principal.principalId(),
                taskId, sessionId, kind, AttentionState.OPEN, title, body,
                evidence == null ? "null" : evidence,
                actions == null ? "[]" : actions,
                dedupeKey, now, now, null, null));
        if (item.attentionId().equals(attentionId)) {
            appendEvent(item, SessionEventType.ATTENTION_CREATED, now);
        }
        return item;
    }

    public List<AttentionItem> listOpen(String tenantId, String principalId) {
        return items.listOpen(tenantId, principalId);
    }

    public java.util.Optional<AttentionItem> find(String attentionId) {
        return items.find(attentionId);
    }

    private void validate(Principal principal, String taskId, String sessionId) {
        if (taskId != null && tasks != null) {
            Task task = tasks.find(taskId)
                    .orElseThrow(() -> new IllegalArgumentException("Task 不存在: " + taskId));
            if (!task.tenantId().equals(principal.tenantId())
                    || !task.principalId().equals(principal.principalId())) {
                throw new IllegalArgumentException("Task 不属于该 Principal: " + taskId);
            }
        }
        if (sessionId != null && sessions != null) {
            Session session = sessions.find(sessionId)
                    .orElseThrow(() -> new IllegalArgumentException("Session 不存在: " + sessionId));
            if (!session.scope().tenantId().equals(principal.tenantId())
                    || !session.scope().principalId().equals(principal.principalId())) {
                throw new IllegalArgumentException("Session 不属于该 Principal: " + sessionId);
            }
            if (taskId != null && session.taskId() != null
                    && !taskId.equals(session.taskId())) {
                throw new IllegalArgumentException("Session 不属于该 Task: " + sessionId);
            }
        }
    }

    public AttentionItem resolve(String attentionId, AttentionState state, String resolvedBy) {
        AttentionItem item = items.find(attentionId)
                .orElseThrow(() -> new IllegalStateException("Attention 不存在: " + attentionId));
        Instant now = clock.now();
        AttentionItem resolved = item.resolve(state, resolvedBy, now);
        items.resolve(attentionId, state, resolvedBy, now);
        appendEvent(resolved, SessionEventType.ATTENTION_RESOLVED, now);
        return resolved;
    }

    private void appendEvent(AttentionItem item, SessionEventType type, Instant at) {
        if (events == null) {
            return;
        }
        String sessionId = item.sessionId() != null
                ? item.sessionId()
                : item.taskId() != null
                ? "task-" + item.taskId()
                : "principal-" + item.principalId();
        events.append(new SessionEvent(
                0, ids.next("evt_"), item.tenantId(), item.principalId(),
                item.taskId(), sessionId, type,
                "{\"attentionId\":\"" + item.attentionId()
                        + "\",\"kind\":\"" + item.kind().name() + "\"}", at));
    }
}
