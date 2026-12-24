package io.github.grandtheory.moss.harness;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ProviderCompatibility;
import io.github.grandtheory.moss.domain.ProviderModel;

/** 构建期内置的只读 Provider 目录；K1 只有 Xiaomi 一条路由。 */
public final class StaticModelProviderCatalog implements ModelProviderCatalog {

    /** K1 唯一内置的 provider id；新增 Provider 需要发版。 */
    public static final String XIAOMI_PROVIDER_ID = "xiaomi";

    private final List<ModelProvider> providers;

    public StaticModelProviderCatalog(List<ModelProvider> providers) {
        this.providers = List.copyOf(providers);
    }

    @Override
    public List<ModelProvider> list() {
        return providers;
    }

    @Override
    public Optional<ModelProvider> find(String providerId) {
        return providers.stream()
                .filter(provider -> provider.providerId().equals(providerId))
                .findFirst();
    }

    /** 从当前 DSH 全局参数构造 Xiaomi 描述；baseURL/密钥名不进 AgentDefinition。 */
    public static ModelProvider xiaomi(String providerId, String modelId, String apiKeyEnv) {
        return new ModelProvider(
                providerId,
                "Xiaomi MiMo",
                ModelProvider.ANTHROPIC_MESSAGES,
                "https://api.xiaomimimo.com/anthropic",
                apiKeyEnv,
                List.of(new ProviderModel(modelId, modelId, 1_048_576, List.of())),
                // MiMo 的 Anthropic 端点允许无签名 thinking；声明后历史 thinking
                // 按 thinking 块原样回传，不会被 pi-ai 降级成正文。
                ProviderCompatibility.UNSIGNED_THINKING);
    }
}
