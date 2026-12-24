package io.github.grandtheory.moss.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Instant;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AssignmentStage;

class AssignmentStageProjectorTest {

    private static final Instant NOW = Instant.parse("2026-12-24T00:00:00Z");

    private static Assignment assignment() {
        return new Assignment("asg_1", "t_1", "p_1", "ws_1", "server", "s_main", "s_worker",
                "req_1", AssignmentMode.CONTINUE, "title", "msg_1", NOW, null, null, null);
    }

    private static AssignmentDelivery delivery(Instant dispatchedAt, Instant ackedAt,
                                               Instant leaseExpiresAt, Instant reconciledAt) {
        return new AssignmentDelivery("del_1", "asg_1", "server", 1, "lease_1",
                dispatchedAt, ackedAt, leaseExpiresAt, null, null, reconciledAt);
    }

    private static AssignmentReport report(AssignmentReportKind kind, Instant at,
                                           String messageId) {
        return new AssignmentReport("rp_" + messageId, "asg_1", kind, "summary", "[]",
                at, "s_worker", "1", messageId);
    }

    @Test
    void derivesAllStagesFromFacts() {
        Assignment base = assignment();
        assertThat(AssignmentStageProjector.project(base, List.of(), List.of(), false, NOW))
                .isEqualTo(AssignmentStage.QUEUED);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, null, NOW.plusSeconds(60), null)),
                List.of(), false, NOW)).isEqualTo(AssignmentStage.DISPATCHING);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, NOW.plusSeconds(1), NOW.plusSeconds(60), null)),
                List.of(), false, NOW)).isEqualTo(AssignmentStage.RUNNING);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, NOW.plusSeconds(1), NOW.plusSeconds(60), null)),
                List.of(report(AssignmentReportKind.WAITING, NOW.plusSeconds(2), "m1")),
                false, NOW)).isEqualTo(AssignmentStage.WAITING_INPUT);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, NOW.plusSeconds(1), NOW.plusSeconds(60), null)),
                List.of(), true, NOW)).isEqualTo(AssignmentStage.WAITING_INPUT);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, NOW.plusSeconds(1), NOW.plusSeconds(60), null)),
                List.of(report(AssignmentReportKind.READY, NOW.plusSeconds(2), "m2")),
                false, NOW)).isEqualTo(AssignmentStage.REPORTED);
        assertThat(AssignmentStageProjector.project(base.cancel(NOW, "stopped"),
                List.of(delivery(NOW, NOW.plusSeconds(1), NOW.plusSeconds(60), null)),
                List.of(report(AssignmentReportKind.READY, NOW.plusSeconds(2), "m3")),
                false, NOW)).isEqualTo(AssignmentStage.CANCELLED);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, null, NOW.minusSeconds(1), null)),
                List.of(), false, NOW)).isEqualTo(AssignmentStage.UNKNOWN);
        assertThat(AssignmentStageProjector.project(base,
                List.of(delivery(NOW, null, null, NOW)),
                List.of(), false, NOW)).isEqualTo(AssignmentStage.UNKNOWN);
    }

    @Test
    void progressDoesNotChangeDeliveryStageAndTerminalReportWins() {
        Assignment base = assignment();
        AssignmentDelivery acked = delivery(NOW, NOW.plusSeconds(1), NOW.plusSeconds(60), null);
        assertThat(AssignmentStageProjector.project(base, List.of(acked),
                List.of(report(AssignmentReportKind.PROGRESS, NOW.plusSeconds(2), "m1")),
                false, NOW)).isEqualTo(AssignmentStage.RUNNING);
        assertThat(AssignmentStageProjector.project(base, List.of(acked),
                List.of(report(AssignmentReportKind.FAILED, NOW.plusSeconds(2), "m2")),
                true, NOW)).isEqualTo(AssignmentStage.REPORTED);
        // 终态一旦出现就单调保持 REPORTED，后续 progress 不能把阶段翻回去。
        assertThat(AssignmentStageProjector.project(base, List.of(acked), List.of(
                report(AssignmentReportKind.READY, NOW.plusSeconds(2), "m3"),
                report(AssignmentReportKind.PROGRESS, NOW.plusSeconds(3), "m4")),
                false, NOW)).isEqualTo(AssignmentStage.REPORTED);
    }
}
