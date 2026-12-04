package io.github.grandtheory.moss.application.port;

/**
 * 轮次进行中的原始事件，供渠道投影到自己的界面。
 *
 * <p>应用层不认识事件内容：{@code type} 只用于过滤/观测，{@code json} 是内核给出的
 * 完整事件（渠道按自己的线协议原样转发）。这样 UI 能看到工具调用、思考和步骤，
 * 而不只是最终文本。
 */
public record TurnEvent(String type, String json) {

    public TurnEvent {
        if (type == null || type.isBlank()) {
            throw new IllegalArgumentException("type 不能为空");
        }
        if (json == null || json.isBlank()) {
            throw new IllegalArgumentException("json 不能为空");
        }
    }
}
