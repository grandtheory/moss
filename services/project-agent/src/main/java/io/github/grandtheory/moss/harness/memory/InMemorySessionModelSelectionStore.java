package io.github.grandtheory.moss.harness.memory;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.ModelSelection;

/** 契约测试用的内存 Session 模型选择表。 */
public final class InMemorySessionModelSelectionStore implements SessionModelSelectionStore {

    private final SessionStore sessions;
    private final Map<String, ModelSelection> selections = new ConcurrentHashMap<>();

    public InMemorySessionModelSelectionStore(SessionStore sessions) {
        this.sessions = sessions;
    }

    @Override
    public Optional<ModelSelection> find(String sessionId) {
        return Optional.ofNullable(selections.get(sessionId));
    }

    @Override
    public synchronized void save(String sessionId, ModelSelection selection) {
        if (sessions.find(sessionId).isEmpty()) {
            throw new IllegalStateException("未知 Session: " + sessionId);
        }
        selections.put(sessionId, selection);
    }
}
