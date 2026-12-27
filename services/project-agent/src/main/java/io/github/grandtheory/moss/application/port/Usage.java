package io.github.grandtheory.moss.application.port;

/** 一轮的 token 用量；内核没报时用 {@link #EMPTY}。 */
public record Usage(long inputTokens, long outputTokens) {

    public static final Usage EMPTY = new Usage(0, 0);

    public Usage {
        if (inputTokens < 0 || outputTokens < 0) {
            throw new IllegalArgumentException("token 用量不能为负数");
        }
    }

    public Usage plus(Usage other) {
        return new Usage(inputTokens + other.inputTokens, outputTokens + other.outputTokens);
    }
}
