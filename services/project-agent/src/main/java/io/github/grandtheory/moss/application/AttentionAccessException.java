package io.github.grandtheory.moss.application;

/** refs 指向的项目 / 会话不存在或不属于当前 Principal。 */
public final class AttentionAccessException extends RuntimeException {

    public AttentionAccessException(String message) {
        super(message);
    }
}
