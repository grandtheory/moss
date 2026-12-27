package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 一条按 Assignment 归属的回执；摘要与引用在 PG，正文在 DSH / artifact。 */
public record AssignmentReport(
        String reportId,
        String assignmentId,
        AssignmentReportKind kind,
        String summary,
        String artifactRefs,
        Instant reportedAt,
        String sourceSessionId,
        String sourceTurnId,
        String messageId) {

    public static final int SUMMARY_MAX = 2000;

    public AssignmentReport {
        DomainChecks.requireId(reportId, "reportId");
        DomainChecks.requireId(assignmentId, "assignmentId");
        DomainChecks.requirePresent(kind, "kind");
        DomainChecks.requireText(summary, "summary");
        if (summary.codePointCount(0, summary.length()) > SUMMARY_MAX) {
            throw new IllegalArgumentException("summary 超过 " + SUMMARY_MAX + " 字符");
        }
        DomainChecks.requirePresent(artifactRefs, "artifactRefs");
        DomainChecks.requirePresent(reportedAt, "reportedAt");
        DomainChecks.requireId(sourceSessionId, "sourceSessionId");
        if (sourceTurnId != null) {
            DomainChecks.requireId(sourceTurnId, "sourceTurnId");
        }
        DomainChecks.requireId(messageId, "messageId");
    }
}
