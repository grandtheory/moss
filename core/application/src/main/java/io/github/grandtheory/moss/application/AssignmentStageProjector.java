package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;

import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AssignmentStage;

/** 从 Assignment 事实派生只读阶段；不写回数据库。 */
public final class AssignmentStageProjector {

    private AssignmentStageProjector() {
    }

    public static AssignmentStage project(Assignment assignment,
                                          List<AssignmentDelivery> deliveries,
                                          List<AssignmentReport> reports,
                                          boolean hasOpenAttention,
                                          Instant now) {
        if (assignment.cancelled()) {
            return AssignmentStage.CANCELLED;
        }
        AssignmentDelivery delivery = latestDelivery(deliveries);
        AssignmentReport latestReport = latestReport(reports);
        boolean hasTerminalReport = reports != null
                && reports.stream().anyMatch(report -> report.kind().terminal());
        if (hasTerminalReport) {
            return AssignmentStage.REPORTED;
        }
        if (hasOpenAttention
                || (latestReport != null && latestReport.kind() == AssignmentReportKind.WAITING)) {
            return AssignmentStage.WAITING_INPUT;
        }
        if (delivery == null) {
            return AssignmentStage.QUEUED;
        }
        if (delivery.ackedAt() != null) {
            return AssignmentStage.RUNNING;
        }
        if (delivery.reconciledAt() != null) {
            return AssignmentStage.UNKNOWN;
        }
        if (delivery.leaseExpiresAt() != null && !delivery.leaseExpiresAt().isAfter(now)) {
            return AssignmentStage.UNKNOWN;
        }
        if (delivery.dispatchedAt() != null) {
            return AssignmentStage.DISPATCHING;
        }
        return AssignmentStage.QUEUED;
    }

    private static AssignmentDelivery latestDelivery(List<AssignmentDelivery> deliveries) {
        if (deliveries == null || deliveries.isEmpty()) {
            return null;
        }
        return deliveries.stream()
                .max(Comparator.comparingInt(AssignmentDelivery::attemptNo))
                .orElse(null);
    }

    private static AssignmentReport latestReport(List<AssignmentReport> reports) {
        if (reports == null || reports.isEmpty()) {
            return null;
        }
        return reports.stream()
                .max(Comparator.comparing(AssignmentReport::reportedAt)
                        .thenComparing(AssignmentReport::reportId))
                .orElse(null);
    }
}
