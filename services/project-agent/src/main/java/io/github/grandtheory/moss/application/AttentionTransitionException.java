package io.github.grandtheory.moss.application;

/** 事项已不是 OPEN，不能再次迁移。 */
public final class AttentionTransitionException extends RuntimeException {

    public AttentionTransitionException(String message) {
        super(message);
    }
}
