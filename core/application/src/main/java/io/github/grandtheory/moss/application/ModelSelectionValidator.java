package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.ProviderModel;

/** 把 provider/model/effort 放进全局目录里校验；应用层共用这一处规则。 */
final class ModelSelectionValidator {

    private final ModelProviderCatalog providers;

    ModelSelectionValidator(ModelProviderCatalog providers) {
        this.providers = providers;
    }

    ModelProvider require(ModelSelection selection) {
        ModelProvider provider = providers.find(selection.providerId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "未知 provider: " + selection.providerId()));
        ProviderModel model = provider.model(selection.modelId())
                .orElseThrow(() -> new IllegalArgumentException(
                        "provider 不含模型: " + selection.providerId() + "/" + selection.modelId()));
        String effort = selection.reasoningEffort();
        if (effort != null && !model.reasoningEfforts().contains(effort)) {
            throw new IllegalArgumentException(
                    "模型不支持 reasoningEffort: " + effort + "（" + model.modelId() + "）");
        }
        return provider;
    }
}
