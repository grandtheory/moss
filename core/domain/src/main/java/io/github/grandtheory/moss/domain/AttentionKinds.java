package io.github.grandtheory.moss.domain;

/** 内置 producer 使用的已知 kind；插件可以定义自己的 kind，不在这里枚举。 */
public final class AttentionKinds {

    public static final String APPROVAL = "APPROVAL";
    public static final String TURN_COMPLETED = "TURN_COMPLETED";
    public static final String TURN_ERROR = "TURN_ERROR";
    public static final String ASK_QUESTION = "ASK_QUESTION";
    public static final String TOOL_APPROVAL = "TOOL_APPROVAL";

    private AttentionKinds() {
    }
}
