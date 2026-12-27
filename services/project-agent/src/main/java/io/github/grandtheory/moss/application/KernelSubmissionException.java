package io.github.grandtheory.moss.application;

/** 启动 Runtime 或提交一轮失败。 */
public class KernelSubmissionException extends RuntimeException {

    public KernelSubmissionException(String message) {
        super(message);
    }

    public KernelSubmissionException(String message, Throwable cause) {
        super(message, cause);
    }
}
