package io.github.grandtheory.moss.application.port;

import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.ProviderModel;

/** 启动一次 Runtime 所需的 Agent 配置；已由应用层解析并校验。 */
public record AgentRuntimeConfig(
        AgentDefinition definition,
        ModelSelection selection,
        ModelProvider provider) {

    public AgentRuntimeConfig {
        if (definition == null) {
            throw new IllegalArgumentException("definition 不能为 null");
        }
        if (selection == null) {
            throw new IllegalArgumentException("selection 不能为 null");
        }
        if (provider == null) {
            throw new IllegalArgumentException("provider 不能为 null");
        }
        if (!provider.providerId().equals(selection.providerId())) {
            throw new IllegalArgumentException(
                    "selection 与 provider 不一致: " + selection.providerId());
        }
        ProviderModel model = provider.model(selection.modelId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "provider 不含模型: " + selection.providerId() + "/" + selection.modelId()));
        if (selection.reasoningEffort() != null
                && !model.reasoningEfforts().contains(selection.reasoningEffort())) {
            throw new IllegalArgumentException(
                    "模型不支持 reasoningEffort: " + selection.reasoningEffort()
                            + "（" + model.modelId() + "）");
        }
    }
}
