package io.github.grandtheory.moss.domain;

import java.time.Instant;

/**
 * 一条会话的绑定信息；正文（DSH JSONL）不在这里，由存储面保存。
 *
 * <p>v14 增加产品角色：MAIN 是每个 Principal 唯一的总台；WORKER 可以是
 * Task 下的执行会话，也可以是尚未归类的 entry 会话。
 */
public record Session(
        String sessionId,
        SessionScope scope,
        SessionStatus status,
        Instant lastActiveAt,
        SessionRole role,
        String taskId,
        String parentSessionId,
        String subagentLabel,
        String nodeId,
        String title,
        long lastReadSeq,
        Instant archivedAt) {

    public static final String DEFAULT_NODE = "server";

    private static final int TITLE_MAX_CODE_POINTS = 200;

    public Session {
        DomainChecks.requireId(sessionId, "sessionId");
        DomainChecks.requirePresent(scope, "scope");
        DomainChecks.requirePresent(status, "status");
        DomainChecks.requirePresent(lastActiveAt, "lastActiveAt");
        DomainChecks.requirePresent(role, "role");
        DomainChecks.requireId(nodeId, "nodeId");
        if (taskId != null) {
            DomainChecks.requireId(taskId, "taskId");
        }
        if (parentSessionId != null) {
            DomainChecks.requireId(parentSessionId, "parentSessionId");
        }
        if (role == SessionRole.MAIN && (taskId != null || parentSessionId != null)) {
            throw new IllegalArgumentException("MAIN 不能属于 Task，也不能有 parentSessionId");
        }
        if (taskId != null && parentSessionId == null) {
            throw new IllegalArgumentException("Task Worker 必须有 parentSessionId");
        }
        if (parentSessionId != null && taskId == null) {
            throw new IllegalArgumentException("有 parentSessionId 的 Session 必须属于 Task");
        }
        if (title != null) {
            if (title.isBlank()) {
                title = null;
            } else if (title.codePointCount(0, title.length()) > TITLE_MAX_CODE_POINTS) {
                throw new IllegalArgumentException(
                        "title 最多 " + TITLE_MAX_CODE_POINTS + " 个字符");
            }
        }
        if (lastReadSeq < 0) {
            throw new IllegalArgumentException("lastReadSeq 不能为负数");
        }
    }

    /** 兼容旧调用（v48 之前）：默认未归档。 */
    public Session(String sessionId, SessionScope scope, SessionStatus status, Instant lastActiveAt,
                   SessionRole role, String taskId, String parentSessionId, String subagentLabel,
                   String nodeId, String title, long lastReadSeq) {
        this(sessionId, scope, status, lastActiveAt, role, taskId, parentSessionId,
                subagentLabel, nodeId, title, lastReadSeq, null);
    }

    /** 兼容旧调用（v44 之前）：默认无标题、已读游标为 0。 */
    public Session(String sessionId, SessionScope scope, SessionStatus status, Instant lastActiveAt,
                   SessionRole role, String taskId, String parentSessionId, String subagentLabel,
                   String nodeId) {
        this(sessionId, scope, status, lastActiveAt, role, taskId, parentSessionId,
                subagentLabel, nodeId, null, 0L, null);
    }

    /**
     * 兼容旧调用：尚未采纳角色的会话按 entry WORKER 处理。
     *
     * <p>v14 的 Control 采纳 root 时会明确给 MAIN / WORKER；这里的默认值只用于
     * 迁移前的 MOSS 自建会话和既有测试。
     */
    public Session(String sessionId, SessionScope scope, SessionStatus status, Instant lastActiveAt) {
        this(sessionId, scope, status, lastActiveAt, SessionRole.WORKER, null, null, null,
                DEFAULT_NODE, null, 0L, null);
    }

    /** 兼容 v37 之前的 8 参调用：默认绑定内置 server 节点。 */
    public Session(String sessionId, SessionScope scope, SessionStatus status, Instant lastActiveAt,
                   SessionRole role, String taskId, String parentSessionId, String subagentLabel) {
        this(sessionId, scope, status, lastActiveAt, role, taskId, parentSessionId,
                subagentLabel, DEFAULT_NODE, null, 0L, null);
    }

    /** 未结束的会话可以续跑。 */
    public boolean resumable() {
        return status != SessionStatus.ENDED;
    }

    /**
     * 会话显示名：优先 subagentLabel，缺省回退到 DSH 同步的 title，最后回退 sessionId。
     * 本地会话没有 subagentLabel，只能靠 title 作为可读名称。
     */
    public String displayLabel() {
        if (subagentLabel != null && !subagentLabel.isBlank()) {
            return subagentLabel.trim();
        }
        if (title != null && !title.isBlank()) {
            return title.trim();
        }
        return sessionId;
    }

    public Session withStatus(SessionStatus next, Instant at) {
        return new Session(sessionId, scope, next, at, role, taskId, parentSessionId,
                subagentLabel, nodeId, title, lastReadSeq, archivedAt);
    }

    public Session withTitle(String nextTitle) {
        return new Session(sessionId, scope, status, lastActiveAt, role, taskId,
                parentSessionId, subagentLabel, nodeId, nextTitle, lastReadSeq, archivedAt);
    }

    public Session withLastActiveAt(Instant at) {
        return new Session(sessionId, scope, status, at, role, taskId, parentSessionId,
                subagentLabel, nodeId, title, lastReadSeq, archivedAt);
    }

    public Session withLastReadSeq(long nextLastReadSeq) {
        return new Session(sessionId, scope, status, lastActiveAt, role, taskId,
                parentSessionId, subagentLabel, nodeId, title, nextLastReadSeq, archivedAt);
    }

    public Session withArchivedAt(Instant nextArchivedAt) {
        return new Session(sessionId, scope, status, lastActiveAt, role, taskId,
                parentSessionId, subagentLabel, nodeId, title, lastReadSeq, nextArchivedAt);
    }

    public Session asMain() {
        return new Session(sessionId, scope, status, lastActiveAt,
                SessionRole.MAIN, null, null, null, nodeId, title, lastReadSeq, archivedAt);
    }

    public Session asWorker(String taskId, String parentSessionId, String subagentLabel) {
        return new Session(sessionId, scope, status, lastActiveAt,
                SessionRole.WORKER, taskId, parentSessionId, subagentLabel, nodeId,
                title, lastReadSeq, archivedAt);
    }
}
