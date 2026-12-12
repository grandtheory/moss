package io.github.grandtheory.moss.application;

/** 策略不允许该 producer / kind 投递。 */
public final class AttentionPolicyException extends RuntimeException {

    public AttentionPolicyException(String message) {
        super(message);
    }
}
