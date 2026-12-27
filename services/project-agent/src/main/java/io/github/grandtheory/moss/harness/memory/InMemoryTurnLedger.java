package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import io.github.grandtheory.moss.application.toolguard.ActiveTurn;
import io.github.grandtheory.moss.application.toolguard.TurnLedger;

/** 进程内 turn 账本；只服务当前进程的在途轮次。 */
public final class InMemoryTurnLedger implements TurnLedger {

    private final Map<String, ActiveTurn> active = new HashMap<>();

    @Override
    public synchronized ActiveTurn begin(String sessionId, String turnId) {
        ActiveTurn existing = active.get(sessionId);
        if (existing != null) {
            throw new IllegalStateException("Session 已有在途 turn: " + sessionId);
        }
        ActiveTurn turn = new ActiveTurn(turnId, Instant.now());
        active.put(sessionId, turn);
        return turn;
    }

    @Override
    public synchronized void end(String sessionId, String turnId) {
        ActiveTurn current = active.get(sessionId);
        if (current != null && current.turnId().equals(turnId)) {
            active.remove(sessionId);
        }
    }

    @Override
    public synchronized Optional<ActiveTurn> current(String sessionId) {
        return Optional.ofNullable(active.get(sessionId));
    }
}
