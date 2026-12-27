package io.github.grandtheory.moss.projectagent.events;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventSource;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.api.JsonSupport;

/** 追加事件并交给 EventPublisher；eventId 幂等（已存在时不重复发布）。 */
public final class EventRecorder {

    public record Draft(String sessionId, String taskId, SessionEventType type,
                        Map<String, Object> payload, String commandId,
                        String correlationId, String explicitEventId) {
    }

    private final WorkbenchEventService events;
    private final EventPublisher publisher;
    private final Clock clock;
    private final IdGenerator ids;
    private final InstanceIdentity identity;

    public EventRecorder(WorkbenchEventService events, EventPublisher publisher,
                         Clock clock, IdGenerator ids, InstanceIdentity identity) {
        this.events = events;
        this.publisher = publisher;
        this.clock = clock;
        this.ids = ids;
        this.identity = identity;
    }

    public SessionEvent append(String sessionId, String taskId, SessionEventType type,
                               Map<String, Object> payload, String commandId,
                               String correlationId) {
        return append(sessionId, taskId, type, payload, commandId, correlationId, null);
    }

    public SessionEvent append(String sessionId, String taskId, SessionEventType type,
                               Map<String, Object> payload, String commandId,
                               String correlationId, String explicitEventId) {
        SessionEvent stored = appendDeferred(sessionId, taskId, type, payload,
                commandId, correlationId, explicitEventId);
        publish(stored);
        return stored;
    }

    /** 只持久化、不立即发布；调用方在发完 command result 后调用 {@link #publish}。 */
    public SessionEvent appendDeferred(String sessionId, String taskId, SessionEventType type,
                                       Map<String, Object> payload, String commandId,
                                       String correlationId, String explicitEventId) {
        return appendDeferredBatch(List.of(new Draft(sessionId, taskId, type, payload,
                commandId, correlationId, explicitEventId))).getFirst();
    }

    /** 事务性批量持久化（不发布）；任一失败整批回滚，调用方按 result 时机 release/publish。 */
    public List<SessionEvent> appendDeferredBatch(List<Draft> batch) {
        if (batch == null || batch.isEmpty()) {
            return List.of();
        }
        List<SessionEvent> drafts = new ArrayList<>();
        for (Draft item : batch) {
            publisher.prepare(item.sessionId());
            drafts.add(draft(item));
        }
        events.appendAll(drafts);
        List<SessionEvent> stored = new ArrayList<>();
        for (SessionEvent draft : drafts) {
            try {
                stored.add(events.findByEventId(draft.eventId()).orElse(draft));
            } catch (RuntimeException readFailure) {
                // 批量已提交成功；提交后的回读失败不应被当成写入失败而回滚/停止已受理轮次。
                stored.add(draft);
            }
        }
        return stored;
    }

    private SessionEvent draft(Draft item) {
        String eventId = item.explicitEventId() == null || item.explicitEventId().isBlank()
                ? ids.next("evt_") : item.explicitEventId();
        Optional<SessionEvent> existing = events.findByEventId(eventId);
        if (existing.isPresent()) {
            return existing.get();
        }
        LinkedHashMap<String, Object> storedPayload = new LinkedHashMap<>();
        if (item.payload() != null) {
            storedPayload.putAll(item.payload());
        }
        if (item.commandId() != null && !item.commandId().isBlank()) {
            storedPayload.put("commandId", item.commandId());
        }
        if (item.correlationId() != null && !item.correlationId().isBlank()) {
            storedPayload.put("correlationId", item.correlationId());
        }
        return new SessionEvent(
                0, eventId, identity.tenantId(), identity.principalId(),
                item.taskId(), item.sessionId(), item.type(), JsonSupport.toJson(storedPayload),
                clock.now(), null, SessionEventSource.SYSTEM, null);
    }

    public void hold(String sessionId, String eventId) {
        publisher.hold(sessionId, eventId);
    }

    public void release(String sessionId, String eventId) {
        publisher.release(sessionId, eventId);
    }

    public void publish(SessionEvent stored) {
        publisher.onEvent(stored);
    }
}
