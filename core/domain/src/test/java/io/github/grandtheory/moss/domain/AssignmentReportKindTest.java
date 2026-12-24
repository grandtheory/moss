package io.github.grandtheory.moss.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Map;

import org.junit.jupiter.api.Test;

class AssignmentReportKindTest {

    @Test
    void allSixKindsRoundTripAndKeepTerminalSemantics() {
        Map<String, AssignmentReportKind> expected = Map.of(
                "progress", AssignmentReportKind.PROGRESS,
                "waiting", AssignmentReportKind.WAITING,
                "ready", AssignmentReportKind.READY,
                "blocked", AssignmentReportKind.BLOCKED,
                "failed", AssignmentReportKind.FAILED,
                "dropped", AssignmentReportKind.DROPPED);
        assertThat(AssignmentReportKind.values()).hasSize(6);
        expected.forEach((dbValue, kind) -> {
            assertThat(kind.dbValue()).isEqualTo(dbValue);
            assertThat(AssignmentReportKind.fromDb(dbValue)).isEqualTo(kind);
        });
        assertThat(AssignmentReportKind.PROGRESS.terminal()).isFalse();
        assertThat(AssignmentReportKind.WAITING.terminal()).isFalse();
        assertThat(AssignmentReportKind.READY.terminal()).isTrue();
        assertThat(AssignmentReportKind.BLOCKED.terminal()).isTrue();
        assertThat(AssignmentReportKind.FAILED.terminal()).isTrue();
        assertThat(AssignmentReportKind.DROPPED.terminal()).isTrue();
    }

    @Test
    void unknownDbKindIsRejected() {
        assertThatThrownBy(() -> AssignmentReportKind.fromDb("unknown"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
