package io.github.grandtheory.moss.harness.support;

import java.time.Instant;
import java.util.Comparator;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;

/** 契约测试用的内存 Session 表。 */
public final class InMemorySessionStore implements SessionStore {

    private final Map<String, Session> sessions = new ConcurrentHashMap<>();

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
    public void save(Session session) {
        sessions.put(session.sessionId(), session);
    }

    @Override
    public void touch(String sessionId, Instant at) {
        sessions.computeIfPresent(sessionId,
                (id, session) -> new Session(id, session.scope(), session.status(), at));
    }
}
