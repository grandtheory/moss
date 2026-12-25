package io.github.grandtheory.moss.projectagent.api;

/** operation 输出；afterResult 用于异步受理后在 result 发出后再冲刷事件。 */
public record OperationOutcome(Object payload, Runnable afterResult) {

    public OperationOutcome(Object payload) {
        this(payload, null);
    }

    public static OperationOutcome async(Object payload, Runnable afterResult) {
        return new OperationOutcome(payload, afterResult);
    }
}
