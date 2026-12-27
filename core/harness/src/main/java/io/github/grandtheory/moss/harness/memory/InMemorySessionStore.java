package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;

/** 契约测试用的内存 Session 表。 */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();
    private final Set<String> adopted = ConcurrentHashMap.newKeySet();

    @Override
    public Optional<Session> find(String sessionId) {
        return Optional.ofNullable(sessions.get(sessionId));
    }

    @Override
    public Optional<Session> findMain(String tenantId, String principalId) {
        return sessions.values().stream()
                .filter(session -> session.role() == SessionRole.MAIN)
                .filter(Session::resumable)
                .filter(session -> session.scope().tenantId().equals(tenantId))
                .filter(session -> session.scope().principalId().equals(principalId))
                .max(Comparator.comparing(Session::lastActiveAt));
    }

    @Override
    public List<Session> listByTask(String tenantId, String principalId, String taskId) {
        return sessions.values().stream()
                .filter(session -> session.taskId() != null && session.taskId().equals(taskId))
                .filter(session -> session.scope().tenantId().equals(tenantId))
                .filter(session -> session.scope().principalId().equals(principalId))
                .sorted(Comparator.comparing(Session::lastActiveAt).reversed())
                .toList();
    }

    @Override
    public synchronized void adoptRoot(Session session) {
        Session existing = sessions.get(session.sessionId());
        if (existing != null && existing.taskId() != null) {
            // 迟到的 session/created 不能把已挂到 Task 的 Worker 覆盖回未归属。
            adopted.add(session.sessionId());
            return;
        }
        if (session.role() == SessionRole.MAIN) {
            boolean otherMain = sessions.values().stream()
                    .anyMatch(other -> other.role() == SessionRole.MAIN
                            && other.resumable()
                            && other.scope().tenantId().equals(session.scope().tenantId())
                            && other.scope().principalId().equals(session.scope().principalId())
                            && !other.sessionId().equals(session.sessionId()));
            if (otherMain) {
                throw new IllegalStateException("同一 Principal 只能有一条未结束 MAIN");
            }
        }
        adopted.add(session.sessionId());
        sessions.put(session.sessionId(), session);
    }

    @Override
    public synchronized void adoptWorker(Session session) {
        if (session.role() != SessionRole.WORKER) {
            throw new IllegalArgumentException("adoptWorker 需要 WORKER");
        }
        adopted.add(session.sessionId());
        sessions.put(session.sessionId(), session);
    }

    @Override
    public Optional<Session> findLatestResumable(SessionScope scope) {
        return sessions.values().stream()
                .filter(session -> session.scope().equals(scope))
                .filter(Session::resumable)
                .max(Comparator.comparing(Session::lastActiveAt));
    }

    @Override
    public Optional<Session> findLatestMossResumable(SessionScope scope) {
        return sessions.values().stream()
                .filter(session -> session.scope().equals(scope))
                .filter(Session::resumable)
                .filter(session -> !adopted.contains(session.sessionId()))
                .max(Comparator.comparing(Session::lastActiveAt));
    }

    @Override
    public synchronized Session findOrCreate(
            SessionScope scope, String candidateSessionId, Instant at) {
        return findLatestMossResumable(scope).orElseGet(() -> {
            Session created = new Session(
                    candidateSessionId, scope, SessionStatus.ACTIVE, at);
            sessions.put(candidateSessionId, created);
            return created;
        });
    }

    @Override
    public synchronized void save(Session session) {
        Session existing = sessions.get(session.sessionId());
        if (existing != null && existing.status() == SessionStatus.ENDED
                && session.status() != SessionStatus.ENDED) {
            return;
        }
        if (existing != null) {
            sessions.put(session.sessionId(), new Session(
                    session.sessionId(), session.scope(), session.status(),
                    session.lastActiveAt(), session.role(), session.taskId(),
                    session.parentSessionId(), session.subagentLabel(), session.nodeId(),
                    existing.title(), existing.lastReadSeq(), existing.archivedAt()));
            return;
        }
        sessions.put(session.sessionId(), session);
    }

    @Override
    public synchronized void adopt(Session session) {
        adopted.add(session.sessionId());
        sessions.put(session.sessionId(), session);
    }

    @Override
    public synchronized void revive(String sessionId, Instant at) {
        Session existing = sessions.get(sessionId);
        if (existing != null && adopted.contains(sessionId)) {
            sessions.put(sessionId, existing.withStatus(SessionStatus.ACTIVE, at));
        }
    }

    @Override
    public void touch(String sessionId, Instant at) {
        sessions.computeIfPresent(sessionId, (id, session) ->
                session.status() == SessionStatus.ENDED
                        ? session
                        : session.withStatus(session.status(), at));
    }

    @Override
    public synchronized void updateTitle(String sessionId, String title) {
        sessions.computeIfPresent(sessionId, (id, session) -> session.withTitle(title));
    }

    @Override
    public synchronized void updateLastReadSeq(String sessionId, long lastReadSeq) {
        sessions.computeIfPresent(sessionId, (id, session) ->
                session.withLastReadSeq(Math.max(session.lastReadSeq(), lastReadSeq)));
    }

    @Override
    public synchronized void updateArchivedAt(String sessionId, Instant archivedAt) {
        sessions.computeIfPresent(sessionId, (id, session) -> session.withArchivedAt(archivedAt));
    }
}
