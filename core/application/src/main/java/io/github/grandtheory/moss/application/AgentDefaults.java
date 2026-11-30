package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.domain.ModelSelection;

/** 没有 AgentDefinition 行时使用的部署默认值；由 harness 从现有 CLI 参数构造。 */
public record AgentDefaults(ModelSelection model) {

    public AgentDefaults {
        if (model == null) {
            throw new IllegalArgumentException("model 不能为 null");
        }
    }
}
