package io.github.grandtheory.moss.application;

/** 渠道身份已属于另一个 Principal；拒绝绑定，不做静默合并。 */
public class IdentityAlreadyBoundException extends RuntimeException {

    public IdentityAlreadyBoundException(String message) {
        super(message);
    }
}
