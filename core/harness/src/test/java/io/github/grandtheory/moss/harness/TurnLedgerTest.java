package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.harness.memory.InMemoryTurnLedger;

/** T5：一个 session 同时只有一个在途 turn。 */
class TurnLedgerTest {

    private final InMemoryTurnLedger ledger = new InMemoryTurnLedger();

    @Test
    void beginEndAndSingleActiveTurn() {
        assertThat(ledger.current("s_a")).isEmpty();

        ledger.begin("s_a", "t_1");
        assertThat(ledger.current("s_a")).get()
                .extracting(turn -> turn.turnId())
                .isEqualTo("t_1");

        assertThatThrownBy(() -> ledger.begin("s_a", "t_2"))
                .isInstanceOf(IllegalStateException.class);

        ledger.end("s_a", "other");
        assertThat(ledger.current("s_a")).isPresent();

        ledger.end("s_a", "t_1");
        assertThat(ledger.current("s_a")).isEmpty();

        ledger.begin("s_a", "t_2");
        assertThat(ledger.current("s_a")).get()
                .extracting(turn -> turn.turnId())
                .isEqualTo("t_2");
    }

    @Test
    void sessionsAreIndependent() {
        ledger.begin("s_a", "t_1");
        ledger.begin("s_b", "t_2");

        assertThat(ledger.current("s_a")).get()
                .extracting(turn -> turn.turnId()).isEqualTo("t_1");
        assertThat(ledger.current("s_b")).get()
                .extracting(turn -> turn.turnId()).isEqualTo("t_2");
    }
}
