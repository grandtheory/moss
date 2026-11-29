package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 一条会话的绑定信息；正文（DSH JSONL）不在这里，由存储面保存。
 */
public record Session(
        String sessionId,
        SessionScope scope,
        SessionStatus status,
        Instant lastActiveAt) {

    public Session {
        DomainChecks.requireText(sessionId, "sessionId");
        DomainChecks.requirePresent(scope, "scope");
        DomainChecks.requirePresent(status, "status");
        DomainChecks.requirePresent(lastActiveAt, "lastActiveAt");
    }

    /** 未结束的会话可以续跑。 */
    public boolean resumable() {
        return status != SessionStatus.ENDED;
    }
}
