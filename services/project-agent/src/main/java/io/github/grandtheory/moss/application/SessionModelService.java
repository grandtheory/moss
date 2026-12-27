package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.AgentRuntimeLookup;
import io.github.grandtheory.moss.application.port.KernelInvalidation;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.TenancyRules;

/** Session 级模型选择：持久化用户意图，并让下一次 prompt 重开 Runtime。 */
public final class SessionModelService {

    private final SessionModelSelectionStore selections;
    private final AgentDefinitionService definitions;
    private final AgentRuntimeLookup runtimeConfigs;
    private final ModelSelectionValidator validator;
    private final KernelInvalidation invalidation;

    public SessionModelService(SessionModelSelectionStore selections,
                               AgentDefinitionService definitions,
                               AgentRuntimeLookup runtimeConfigs,
                               ModelProviderCatalog providers,
                               KernelInvalidation invalidation) {
        this.selections = selections;
        this.definitions = definitions;
        this.runtimeConfigs = runtimeConfigs;
        this.validator = new ModelSelectionValidator(providers);
        this.invalidation = invalidation;
    }

    public ModelSelection current(TenancyContext context) {
        requireScope(context);
        return runtimeConfigs.find(context.session().sessionId())
                .map(config -> config.selection())
                .orElseGet(() -> definitions.find(context).defaultModel());
    }

    /**
     * 选择下一次 Runtime 使用的模型；当前在途轮次不受影响。
     *
     * <p>显式选择总是落库并递增 generation：Agent 默认配置变更后，同样选择也能
     * 强制下一轮重启；旧选择在目录里失效时也能直接改到合法值，不依赖当前值可解析。
     */
    public ModelSelection select(TenancyContext context, ModelSelection selection) {
        requireScope(context);
        validator.require(selection);
        selections.save(context.session().sessionId(), selection);
        invalidation.invalidate(context.session().sessionId());
        return selection;
    }

    private static void requireScope(TenancyContext context) {
        TenancyRules.requireSessionScope(
                context.session(), context.tenant(), context.principal(),
                context.workspace(), context.agent());
    }
}
