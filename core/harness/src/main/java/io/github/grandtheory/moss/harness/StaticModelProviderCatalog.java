package io.github.grandtheory.moss.harness;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ProviderCompatibility;
import io.github.grandtheory.moss.domain.ProviderModel;

/** 构建期内置的只读 Provider 目录：Xiaomi、DeepSeek 与自动路由。 */
public final class StaticModelProviderCatalog implements ModelProviderCatalog {

    /** 内置 provider id；新增 Provider 需要发版。 */
    public static final String XIAOMI_PROVIDER_ID = "xiaomi";
    public static final String DEEPSEEK_PROVIDER_ID = "deepseek";
    /** 「自动」是一个由 Moss 插件实现的虚拟 provider，不是 pi-ai 路由。 */
    public static final String AUTO_PROVIDER_ID = "moss";
    public static final String AUTO_MODEL_ID = "auto";
    public static final String AUTO_API = ModelProvider.MOSS_AUTO_ROUTE;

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
        String modelName = "mimo-v2.6-flash".equals(modelId) ? "MiMo V2.6 Flash" : modelId;
        return new ModelProvider(
                providerId,
                "Xiaomi MiMo",
                ModelProvider.ANTHROPIC_MESSAGES,
                "https://api.xiaomimimo.com/anthropic",
                apiKeyEnv,
                List.of(new ProviderModel(modelId, modelName, 1_048_576, List.of())),
                // MiMo 的 Anthropic 端点允许无签名 thinking；声明后历史 thinking
                // 按 thinking 块原样回传，不会被 pi-ai 降级成正文。
                ProviderCompatibility.UNSIGNED_THINKING);
    }

    /** DeepSeek V4.1 Flash：Anthropic Messages 端点，支持图片与 thinking。 */
    public static ModelProvider deepseek(String providerId, String modelId, String apiKeyEnv) {
        return new ModelProvider(
                providerId,
                "DeepSeek",
                ModelProvider.ANTHROPIC_MESSAGES,
                "https://api.deepseek.com/anthropic",
                apiKeyEnv,
                List.of(new ProviderModel(
                        modelId, "DeepSeek V4.1 Flash", 1_000_000, List.of())),
                // DeepSeek 端点不校验 thinking 签名，但要求回传 thinking 块；
                // 开启后 pi-ai 不会把空签名 thinking 降级成正文。
                ProviderCompatibility.UNSIGNED_THINKING);
    }

    /** 自动路由：由 moss-model-router 插件注册为 DSH LLM adapter，不写进 llm-pi-ai。 */
    public static ModelProvider mossAuto(String providerId, String modelId) {
        return new ModelProvider(
                providerId,
                "Moss",
                AUTO_API,
                // 占位地址，永远不被拨号；真实请求由插件委托给 xiaomi/deepseek。
                "http://127.0.0.1/auto",
                null,
                List.of(new ProviderModel(
                        modelId, "自动", 1_000_000, List.of())));
    }
}
