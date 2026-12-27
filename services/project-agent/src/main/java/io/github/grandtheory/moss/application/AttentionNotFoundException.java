package io.github.grandtheory.moss.application;

/** 事项不存在或不属于当前 Principal。 */
public final class AttentionNotFoundException extends RuntimeException {

    public AttentionNotFoundException(String message) {
        super(message);
    }
}
