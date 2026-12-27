package io.github.grandtheory.moss.projectagent.turns;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.harness.MossServer;

/** 生产 TurnExecutor：委托 MossServer 的 session 提交与停止入口。 */
public final class MossTurnExecutor implements TurnExecutor {

    private final MossServer server;

    public MossTurnExecutor(MossServer server) {
        this.server = server;
    }

    @Override
    public TurnResult submit(String tenantId, String principalId, String sessionId,
                             String text, Consumer<TurnEvent> events, Runnable onAccepted) {
        return server.submitSession(tenantId, principalId, sessionId, text, events, onAccepted);
    }

    @Override
    public TurnResult submit(String tenantId, String principalId, String sessionId,
                             String text, Consumer<TurnEvent> events, Runnable onAccepted,
                             BooleanSupplier cancelled) {
        return server.submitSession(tenantId, principalId, sessionId, text, events,
                onAccepted, cancelled);
    }

    @Override
    public boolean stop(String sessionId) {
        return server.stopSession(sessionId);
    }
}
