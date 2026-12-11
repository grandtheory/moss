package io.github.grandtheory.moss.application;

/** 一个新的 root 会话还没有归属；它不是 Session ledger 的一行。 */
public final class SessionPendingException extends RuntimeException {

    private final String sessionId;

    public SessionPendingException(String sessionId) {
        super("Session 等待归属: " + sessionId);
        this.sessionId = sessionId;
    }

    public String sessionId() {
        return sessionId;
    }
}
