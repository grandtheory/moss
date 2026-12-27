package io.github.grandtheory.moss.application.port;

/** 一轮的最终结果；调用方只看这个，不接触内核事件。 */
public record TurnResult(Status status, String finalText, String error, Usage usage) {

    public enum Status {
        FINISHED,
        ABORTED,
        INTERRUPTED,
        FAILED,
        /** 用户显式停止；与内核失败/中断区分。 */
        STOPPED
    }

    public TurnResult {
        if (status == null) {
            throw new IllegalArgumentException("status 不能为空");
        }
        finalText = finalText == null ? "" : finalText;
        usage = usage == null ? Usage.EMPTY : usage;
    }

    public static TurnResult failed(String error) {
        return new TurnResult(Status.FAILED, "", error, Usage.EMPTY);
    }

    public boolean succeeded() {
        return status == Status.FINISHED;
    }
}
