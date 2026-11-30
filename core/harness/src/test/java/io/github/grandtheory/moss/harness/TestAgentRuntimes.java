package io.github.grandtheory.moss.harness;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.AgentRuntimeLookup;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ModelSelection;

/** K1 测试用的固定 Agent 配置：Xiaomi 路由 + 空 persona。 */
final class TestAgentRuntimes {

    static final String PROVIDER_ID = "xiaomi";
    static final String MODEL_ID = "mimo-v2.6-flash";

    private TestAgentRuntimes() {
    }

    static ModelProvider provider(String apiKeyEnv) {
        return provider(PROVIDER_ID, MODEL_ID, apiKeyEnv);
    }

    static ModelProvider provider(String providerId, String modelId, String apiKeyEnv) {
        return StaticModelProviderCatalog.xiaomi(providerId, modelId, apiKeyEnv);
    }

    static AgentRuntimeConfig config(String providerId, String modelId, String apiKeyEnv) {
        return new AgentRuntimeConfig(definition(providerId, modelId),
                new ModelSelection(providerId, modelId, null),
                provider(providerId, modelId, apiKeyEnv));
    }

    static AgentRuntimeConfig config() {
        return config(PROVIDER_ID, MODEL_ID, "XIAOMI_API_KEY");
    }

    static AgentDefinition definition(String providerId, String modelId) {
        return new AgentDefinition("t_default", "p_1", "main@p_1",
                new ModelSelection(providerId, modelId, null), "", "");
    }

    static AgentRuntimeLookup lookup(AgentRuntimeConfig config) {
        return sessionId -> Optional.of(config);
    }

    static ModelProviderCatalog providers(AgentRuntimeConfig config) {
        return new StaticModelProviderCatalog(List.of(config.provider()));
    }
}
