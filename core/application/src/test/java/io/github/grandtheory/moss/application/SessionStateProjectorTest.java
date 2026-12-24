package io.github.grandtheory.moss.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.domain.SessionState;
import io.github.grandtheory.moss.domain.SessionStatus;

class SessionStateProjectorTest {

    @Test
    void projectsAllSevenStatesWithFixedPriority() {
        assertThat(SessionStateProjector.state(SessionStatus.ENDED, true, true, true, true))
                .isEqualTo(SessionState.ENDED);
        assertThat(SessionStateProjector.state(SessionStatus.ACTIVE, true, true, true, true))
                .isEqualTo(SessionState.RUNNING);
        assertThat(SessionStateProjector.state(SessionStatus.ACTIVE, false, true, true, true))
                .isEqualTo(SessionState.NEEDS);
        assertThat(SessionStateProjector.state(SessionStatus.ACTIVE, false, false, true, true))
                .isEqualTo(SessionState.WAITING_INPUT);
        assertThat(SessionStateProjector.state(SessionStatus.DORMANT, false, false, true, true))
                .isEqualTo(SessionState.WAITING_INPUT);
        assertThat(SessionStateProjector.state(SessionStatus.ACTIVE, false, false, false, true))
                .isEqualTo(SessionState.COMPLETED_UNREAD);
        assertThat(SessionStateProjector.state(SessionStatus.ACTIVE, false, false, false, false))
                .isEqualTo(SessionState.IDLE);
        assertThat(SessionStateProjector.state(SessionStatus.IDLE, false, false, false, false))
                .isEqualTo(SessionState.IDLE);
    }

    @Test
    void dormantStaysResumableBucketEvenWithCompletedTurn() {
        assertThat(SessionStateProjector.state(SessionStatus.DORMANT, false, false, false, true))
                .isEqualTo(SessionState.DORMANT);
        assertThat(SessionStateProjector.state(SessionStatus.DORMANT, false, true, false, false))
                .isEqualTo(SessionState.NEEDS);
        assertThat(SessionStateProjector.state(SessionStatus.ENDED, false, false, false, false))
                .isEqualTo(SessionState.ENDED);
    }

    @Test
    void countsAlwaysReturnAllSevenKeys() {
        Map<SessionState, Integer> counts = SessionStateProjector.counts(List.of(
                SessionState.RUNNING,
                SessionState.NEEDS,
                SessionState.WAITING_INPUT,
                SessionState.COMPLETED_UNREAD,
                SessionState.IDLE,
                SessionState.DORMANT,
                SessionState.ENDED,
                SessionState.RUNNING));
        assertThat(counts).containsOnlyKeys(SessionState.values());
        assertThat(counts.get(SessionState.RUNNING)).isEqualTo(2);
        assertThat(counts.get(SessionState.NEEDS)).isEqualTo(1);
        assertThat(counts.get(SessionState.WAITING_INPUT)).isEqualTo(1);
        assertThat(counts.get(SessionState.COMPLETED_UNREAD)).isEqualTo(1);
        assertThat(counts.get(SessionState.IDLE)).isEqualTo(1);
        assertThat(counts.get(SessionState.DORMANT)).isEqualTo(1);
        assertThat(counts.get(SessionState.ENDED)).isEqualTo(1);

        Map<SessionState, Integer> empty = SessionStateProjector.counts(List.of());
        assertThat(empty).containsOnlyKeys(SessionState.values());
        assertThat(empty.values()).allMatch(value -> value == 0);

        Map<SessionState, Integer> nullInput = SessionStateProjector.counts(null);
        assertThat(nullInput).containsOnlyKeys(SessionState.values());
        assertThat(nullInput.values()).allMatch(value -> value == 0);
    }
}
