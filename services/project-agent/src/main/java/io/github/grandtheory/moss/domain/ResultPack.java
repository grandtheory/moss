package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * Worker 结束时交给产品层的结构化收口。
 *
 * <p>四个数组字段是 JSON 文本，domain 不依赖 Jackson；MainSession 只读摘要。
 */
public record ResultPack(
        String resultId,
        String tenantId,
        String principalId,
        String taskId,
        String sessionId,
        String summary,
        String artifacts,
        String evidence,
        String openQuestions,
        String nextSteps,
        Instant createdAt) {

    public ResultPack {
        DomainChecks.requireId(resultId, "resultId");
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireId(taskId, "taskId");
        DomainChecks.requireId(sessionId, "sessionId");
        DomainChecks.requireText(summary, "summary");
        DomainChecks.requirePresent(artifacts, "artifacts");
        DomainChecks.requirePresent(evidence, "evidence");
        DomainChecks.requirePresent(openQuestions, "openQuestions");
        DomainChecks.requirePresent(nextSteps, "nextSteps");
        DomainChecks.requirePresent(createdAt, "createdAt");
    }
}
