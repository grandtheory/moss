package io.github.grandtheory.moss.domain;

import java.util.List;

/** Provider 目录里的一个模型；不包含密钥或网络配置。 */
public record ProviderModel(
        String modelId,
        String displayName,
        int contextWindow,
        List<String> reasoningEfforts) {

    public ProviderModel {
        DomainChecks.requireText(modelId, "modelId");
        DomainChecks.requireText(displayName, "displayName");
        if (contextWindow <= 0) {
            throw new IllegalArgumentException("contextWindow 必须大于 0: " + contextWindow);
        }
        reasoningEfforts = reasoningEfforts == null ? List.of() : List.copyOf(reasoningEfforts);
        if (reasoningEfforts.stream().anyMatch(effort -> effort == null || effort.isBlank())) {
            throw new IllegalArgumentException("reasoningEfforts 不能包含空值");
        }
        if (reasoningEfforts.stream().distinct().count() != reasoningEfforts.size()) {
            throw new IllegalArgumentException("reasoningEfforts 不能重复");
        }
    }
}
