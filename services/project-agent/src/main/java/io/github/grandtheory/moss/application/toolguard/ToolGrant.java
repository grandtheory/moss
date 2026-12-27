package io.github.grandtheory.moss.application.toolguard;

/** 一个 Principal 对某个工具的风险上限。 */
public record ToolGrant(ToolRisk maxRisk) {

    public ToolGrant {
        if (maxRisk == null) {
            throw new IllegalArgumentException("maxRisk 不能为空");
        }
    }
}
