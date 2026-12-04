package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Session;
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
            sessions.put(sessionId, new Session(
                    sessionId, existing.scope(), SessionStatus.ACTIVE, at));
        }
    }

    @Override
    public void touch(String sessionId, Instant at) {
        sessions.computeIfPresent(sessionId, (id, session) ->
                session.status() == SessionStatus.ENDED
                        ? session
                        : new Session(id, session.scope(), session.status(), at));
    }
}
