package io.github.grandtheory.moss.projectagent.turns;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.SessionService;
import io.github.grandtheory.moss.application.TaskService;
import io.github.grandtheory.moss.application.WorkbenchEventService;
import io.github.grandtheory.moss.application.port.ArchivedFilter;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.projectagent.api.ApiViews;
import io.github.grandtheory.moss.projectagent.api.DeterministicIds;
import io.github.grandtheory.moss.projectagent.api.InstanceIdentity;
import io.github.grandtheory.moss.projectagent.events.EventRecorder;

/** 启动恢复：对「有 turn.started 但无对应 turn.ended」的会话补发 INTERRUPTED 终态。 */
public final class SessionRecovery {

    private static final Logger log = LoggerFactory.getLogger(SessionRecovery.class);

    private final SessionService sessions;
    private final TaskService tasks;
    private final WorkbenchEventService events;
    private final EventRecorder recorder;
    private final InstanceIdentity identity;

    public SessionRecovery(SessionService sessions, TaskService tasks,
                           WorkbenchEventService events, EventRecorder recorder,
                           InstanceIdentity identity) {
        this.sessions = sessions;
        this.tasks = tasks;
        this.events = events;
        this.recorder = recorder;
        this.identity = identity;
    }

    public int recoverDanglingTurns() {
        Set<String> sessionIds = new LinkedHashSet<>();
        sessions.findMain(identity.tenantId(), identity.principalId())
                .filter(this::owned)
                .ifPresent(session -> sessionIds.add(session.sessionId()));
        for (Task task : tasks.list(identity.tenantId(), identity.principalId(),
                ArchivedFilter.ALL)) {
            for (Session session : sessions.listByTask(
                    identity.tenantId(), identity.principalId(), task.taskId())) {
                if (owned(session)) {
                    sessionIds.add(session.sessionId());
                }
            }
        }
        int recovered = 0;
        for (String sessionId : sessionIds) {
            try {
                if (recoverSession(sessionId)) {
                    recovered++;
                }
            } catch (RuntimeException failure) {
                log.warn("session recovery failed session={}: {}",
                        sessionId, failure.getMessage());
            }
        }
        return recovered;
    }

    private boolean recoverSession(String sessionId) {
        Optional<SessionEvent> started = events.latestOfType(
                sessionId, SessionEventType.TURN_STARTED);
        if (started.isEmpty()) {
            return false;
        }
        Optional<SessionEvent> ended = events.latestOfType(
                sessionId, SessionEventType.TURN_ENDED);
        if (ended.isPresent() && ended.get().seq() > started.get().seq()) {
            return false;
        }
        Map<String, Object> startedPayload = ApiViews.payloadOf(started.get());
        String eventId = DeterministicIds.interruptedTurnEventId(
                sessionId, started.get().eventId());
        if (events.findByEventId(eventId).isPresent()) {
            return false;
        }
        Object turnId = startedPayload.get("turnId");
        if (turnId == null && startedPayload.get("turn") != null) {
            turnId = "turn-" + startedPayload.get("turn");
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("turnId", turnId);
        payload.put("requestId", startedPayload.get("requestId"));
        payload.put("messageId", startedPayload.get("messageId"));
        payload.put("status", "INTERRUPTED");
        payload.put("finalText", "");
        payload.put("finalTextTruncated", false);
        payload.put("error", "project agent restarted");
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("inputTokens", 0L);
        usage.put("outputTokens", 0L);
        payload.put("usage", usage);
        Session session = sessions.find(sessionId).orElse(null);
        String taskId = session == null ? null : session.taskId();
        recorder.append(sessionId, taskId, SessionEventType.TURN_ENDED,
                payload, null, null, eventId);
        return true;
    }

    private boolean owned(Session session) {
        return session.scope().tenantId().equals(identity.tenantId())
                && session.scope().principalId().equals(identity.principalId())
                && session.scope().workspaceId().equals(identity.workspaceId())
                && session.scope().agentId().equals(identity.agentId());
    }
}
