package io.github.grandtheory.moss.application.toolguard;

import java.time.Instant;
import java.util.Optional;

/** sessionId → 当前在途 turn；由 SessionKernelRegistry 在 begin 成功后登记。 */
public interface TurnLedger {

    ActiveTurn begin(String sessionId, String turnId);

    void end(String sessionId, String turnId);

    Optional<ActiveTurn> current(String sessionId);

    /** 一次性 CLI/未启用时的空实现。 */
    TurnLedger NOOP = new TurnLedger() {
        @Override
        public ActiveTurn begin(String sessionId, String turnId) {
            return new ActiveTurn(turnId, Instant.now());
        }

        @Override
        public void end(String sessionId, String turnId) {
        }

        @Override
        public Optional<ActiveTurn> current(String sessionId) {
            return Optional.empty();
        }
    };
}
