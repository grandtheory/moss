package io.github.grandtheory.moss.domain;

/**
 * 选中的模型路由；不含 baseURL、密钥或任何连接细节。
 *
 * <p>{@code reasoningEffort} 为空表示使用适配器默认值。
 */
public record ModelSelection(
        String providerId,
        String modelId,
        String reasoningEffort) {

    public ModelSelection {
        DomainChecks.requireText(providerId, "providerId");
        DomainChecks.requireText(modelId, "modelId");
        reasoningEffort = reasoningEffort == null || reasoningEffort.isBlank()
                ? null
                : reasoningEffort;
    }
}
