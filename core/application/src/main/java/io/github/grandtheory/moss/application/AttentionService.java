package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.application.port.TransactionRunner;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.Task;

/** Attention inbox：producer 无关的投递、列表、状态迁移与到期。 */
public final class AttentionService {

    private final AttentionStore items;
    private final AttentionPolicyService policies;
    private final SessionEventStore events;
    private final TaskStore tasks;
    private final SessionStore sessions;
    private final IdGenerator ids;
    private final Clock clock;
    private final TransactionRunner transactions;

    private static final TransactionRunner IMMEDIATE = new TransactionRunner() {
        @Override
        public <T> T run(Supplier<T> work) {
            return work.get();
        }
    };

    public AttentionService(AttentionStore items, AttentionPolicyService policies,
                            SessionEventStore events, TaskStore tasks, SessionStore sessions,
                            IdGenerator ids, Clock clock) {
        this(items, policies, events, tasks, sessions, ids, clock, IMMEDIATE);
    }

    public AttentionService(AttentionStore items, AttentionPolicyService policies,
                            SessionEventStore events, TaskStore tasks, SessionStore sessions,
                            IdGenerator ids, Clock clock, TransactionRunner transactions) {
        this.items = items;
        this.policies = policies;
        this.events = events;
        this.tasks = tasks;
        this.sessions = sessions;
        this.ids = ids;
        this.clock = clock;
        this.transactions = transactions;
    }

    public AttentionItem emit(Principal principal, AttentionEnvelope envelope) {
        return emitResult(principal, envelope).item();
    }

    public boolean isEnabled(Principal principal, String producer, String kind) {
        return policies.isEnabled(principal, producer, kind);
    }

    public EmitResult emitResult(Principal principal, AttentionEnvelope envelope) {
        return transactions.run(() -> emitInTransaction(principal, envelope));
    }

    private EmitResult emitInTransaction(Principal principal, AttentionEnvelope envelope) {
        if (!policies.isEnabled(principal, envelope.producer(), envelope.kind())) {
            throw new AttentionPolicyException(
                    "producer 未启用: " + envelope.producer() + "/" + envelope.kind());
        }
        Ref resolved = resolveRefs(principal, envelope.taskId(), envelope.sessionId());
        Instant now = clock.now();
        // 先让已到期的 OPEN 项离开 dedupe 作用域，避免新内容被旧项吞掉。
        expire(principal, now);
        Instant expiresAt = envelope.expiresAt();
        if (expiresAt == null) {
            Integer ttl = policies.ttlSeconds(
                    principal, envelope.producer(), envelope.kind());
            if (ttl != null) {
                expiresAt = now.plusSeconds(ttl);
            }
        }
        if (expiresAt != null && !expiresAt.isAfter(now)) {
            throw new IllegalArgumentException("expiresAt 必须晚于当前时间");
        }
        String attentionId = ids.next("att_");
        AttentionItem draft = new AttentionItem(
                attentionId, principal.tenantId(), principal.principalId(),
                resolved.taskId(), resolved.sessionId(),
                envelope.producer(), envelope.kind(), AttentionState.OPEN,
                envelope.title(), envelope.body(), envelope.payload(), envelope.actions(),
                envelope.dismissible(), envelope.dedupeKey(), expiresAt,
                now, now, null, null, envelope.assignmentId());
        AttentionItem created = items.create(draft);
        boolean deduped = !created.attentionId().equals(attentionId);
        if (!deduped) {
            append(created, SessionEventType.ATTENTION_CREATED, null, null);
        }
        return new EmitResult(created, deduped);
    }

    public List<AttentionItem> list(Principal principal, AttentionQuery query) {
        expire(principal, clock.now());
        return items.list(principal.tenantId(), principal.principalId(), query);
    }

    public AttentionItem get(Principal principal, String attentionId) {
        expire(principal, clock.now());
        AttentionItem item = items.find(attentionId)
                .orElseThrow(() -> new AttentionNotFoundException("Attention 不存在: " + attentionId));
        if (!item.tenantId().equals(principal.tenantId())
                || !item.principalId().equals(principal.principalId())) {
            throw new AttentionNotFoundException("Attention 不存在: " + attentionId);
        }
        return item;
    }

    public AttentionItem transition(Principal principal, String attentionId,
                                    AttentionState to, String by, String reason) {
        if (to != AttentionState.RESOLVED && to != AttentionState.CANCELLED) {
            throw new IllegalArgumentException("transition 只接受 RESOLVED / CANCELLED");
        }
        return transitionInternal(principal, attentionId, to, by, reason);
    }

    public int expire(Principal principal, Instant now) {
        return transactions.run(() -> expireInTransaction(principal, now));
    }

    private int expireInTransaction(Principal principal, Instant now) {
        int changed = 0;
        // 直接按 expires_at 过滤；每批 500，处理完继续，直到没有过期项。
        while (true) {
            List<AttentionItem> expired = items.list(principal.tenantId(),
                    principal.principalId(), AttentionQuery.expired(now, 500));
            if (expired.isEmpty()) {
                return changed;
            }
            for (AttentionItem item : expired) {
                try {
                    items.transition(item.attentionId(), AttentionState.EXPIRED, "system", now);
                } catch (IllegalStateException raced) {
                    // 另一条路径刚处理完这条；下一批自然不会再取到。
                    continue;
                }
                append(item, SessionEventType.ATTENTION_EXPIRED, "system", null);
                changed++;
            }
            if (expired.size() < 500) {
                return changed;
            }
        }
    }

    public int cancelForTask(Principal principal, String taskId, String by, String reason) {
        return transactions.run(() -> cancelForTaskInTransaction(principal, taskId, by, reason));
    }

    private int cancelForTaskInTransaction(Principal principal, String taskId,
                                           String by, String reason) {
        int changed = 0;
        // 每批 500；归档必须取消全部 OPEN，而不是只处理第一页。
        while (true) {
            List<AttentionItem> open = items.list(principal.tenantId(), principal.principalId(),
                    new AttentionQuery(AttentionState.OPEN, null, null, taskId, null, 500));
            if (open.isEmpty()) {
                return changed;
            }
            int before = changed;
            for (AttentionItem item : open) {
                try {
                    items.transition(item.attentionId(), AttentionState.CANCELLED, by, clock.now());
                } catch (IllegalStateException raced) {
                    continue;
                }
                append(item, SessionEventType.ATTENTION_CANCELLED, by, reason);
                changed++;
            }
            if (open.size() < 500 || changed == before) {
                return changed;
            }
        }
    }

    private AttentionItem transitionInternal(Principal principal, String attentionId,
                                             AttentionState to, String by, String reason) {
        return transactions.run(() ->
                transitionInTransaction(principal, attentionId, to, by, reason));
    }

    private AttentionItem transitionInTransaction(Principal principal, String attentionId,
                                                  AttentionState to, String by, String reason) {
        AttentionItem existing = get(principal, attentionId);
        if (existing.state() != AttentionState.OPEN) {
            throw new AttentionTransitionException("Attention 已不是 OPEN: " + attentionId);
        }
        Instant now = clock.now();
        String actor = by == null || by.isBlank() ? "user" : by;
        try {
            items.transition(attentionId, to, actor, now);
        } catch (IllegalStateException raced) {
            // get() 之后被另一条路径处理；按“已不是 OPEN”返回 409。
            throw new AttentionTransitionException("Attention 已不是 OPEN: " + attentionId);
        }
        AttentionItem updated = existing.resolve(to, actor, now);
        SessionEventType type = to == AttentionState.RESOLVED
                ? SessionEventType.ATTENTION_RESOLVED
                : SessionEventType.ATTENTION_CANCELLED;
        append(updated, type, actor, reason);
        return updated;
    }

    private Ref resolveRefs(Principal principal, String taskId, String sessionId) {
        String resolvedTaskId = taskId;
        if (resolvedTaskId != null) {
            String requestedTaskId = resolvedTaskId;
            Task task = tasks.find(requestedTaskId)
                    .orElseThrow(() -> new AttentionAccessException("Task 不存在: " + requestedTaskId));
            if (!task.tenantId().equals(principal.tenantId())
                    || !task.principalId().equals(principal.principalId())) {
                throw new AttentionAccessException("Task 不属于该 Principal: " + resolvedTaskId);
            }
        }
        if (sessionId != null) {
            Session session = sessions.find(sessionId)
                    .orElseThrow(() -> new AttentionAccessException("Session 不存在: " + sessionId));
            if (!session.scope().tenantId().equals(principal.tenantId())
                    || !session.scope().principalId().equals(principal.principalId())) {
                throw new AttentionAccessException("Session 不属于该 Principal: " + sessionId);
            }
            if (resolvedTaskId != null) {
                String expectedTaskId = resolvedTaskId;
                if (session.taskId() != null && !expectedTaskId.equals(session.taskId())) {
                    throw new AttentionAccessException("Session 不属于该 Task: " + sessionId);
                }
            }
            if (resolvedTaskId == null) {
                resolvedTaskId = session.taskId();
            }
        }
        return new Ref(resolvedTaskId, sessionId);
    }

    private void append(AttentionItem item, SessionEventType type, String by, String reason) {
        if (events == null) {
            return;
        }
        String stream = item.sessionId() != null
                ? item.sessionId()
                : item.taskId() != null
                ? "task-" + item.taskId()
                : "principal-" + item.principalId();
        String payload;
        if (type == SessionEventType.ATTENTION_CREATED || type == SessionEventType.ATTENTION_EXPIRED) {
            payload = "{\"attentionId\":" + JsonText.quote(item.attentionId())
                    + ",\"producer\":" + JsonText.quote(item.producer())
                    + ",\"kind\":" + JsonText.quote(item.kind()) + "}";
        } else {
            payload = "{\"attentionId\":" + JsonText.quote(item.attentionId())
                    + ",\"producer\":" + JsonText.quote(item.producer())
                    + ",\"kind\":" + JsonText.quote(item.kind())
                    + ",\"by\":" + JsonText.quote(by)
                    + ",\"reason\":" + JsonText.quote(reason) + "}";
        }
        events.append(new SessionEvent(
                0, ids.next("evt_"), item.tenantId(), item.principalId(),
                item.taskId(), stream, type, payload, clock.now()));
    }

    private record Ref(String taskId, String sessionId) {
    }

    /** 投递结果；deduped=true 表示命中已有 OPEN 事项。 */
    public record EmitResult(AttentionItem item, boolean deduped) {
    }
}
