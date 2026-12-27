package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.audit.WebTurn;
import io.github.grandtheory.moss.application.port.WebTurnStore;

/** 进程内 Web turn 审计；没有 PG 时的 UAT 默认。 */
public final class InMemoryWebTurnStore implements WebTurnStore {

    private final ConcurrentHashMap<String, WebTurn> turns = new ConcurrentHashMap<>();

    @Override
    public void authorized(WebTurn turn) {
        turns.putIfAbsent(turn.turnId(), turn);
    }

    @Override
    public void ended(String turnId, String status, Instant at) {
        turns.computeIfPresent(turnId, (id, turn) -> new WebTurn(
                turn.turnId(), turn.sessionId(), turn.tenantId(), turn.principalId(),
                turn.workspaceId(), turn.agentId(), turn.dshTurn(), status,
                turn.authorizedAt(), at));
    }

    @Override
    public void endedBySessionTurn(
            String sessionId, long dshTurn, String status, Instant at) {
        turns.replaceAll((id, turn) ->
                turn.sessionId().equals(sessionId) && turn.dshTurn() == dshTurn
                        ? new WebTurn(turn.turnId(), turn.sessionId(), turn.tenantId(),
                                turn.principalId(), turn.workspaceId(), turn.agentId(),
                                turn.dshTurn(), status, turn.authorizedAt(), at)
                        : turn);
    }

    @Override
    public Optional<WebTurn> find(String turnId) {
        return Optional.ofNullable(turns.get(turnId));
    }
}
