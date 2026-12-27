package io.github.grandtheory.moss.application;

/** 一轮没有拿到终态：提交失败、超时或等待被中断。 */
public class TurnExecutionException extends RuntimeException {

    public TurnExecutionException(String message) {
        super(message);
    }

    public TurnExecutionException(String message, Throwable cause) {
        super(message, cause);
    }
}
