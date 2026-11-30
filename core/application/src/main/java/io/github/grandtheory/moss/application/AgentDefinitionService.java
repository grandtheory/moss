package io.github.grandtheory.moss.application;

import io.github.grandtheory.moss.application.port.AgentDefinitionCatalog;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.domain.TenancyRules;

/** Agent 默认配置：没有行时用部署默认值；更新只走应用服务。 */
public final class AgentDefinitionService {

    private final AgentDefinitionCatalog definitions;
    private final ModelSelectionValidator validator;
    private final AgentDefaults defaults;

    public AgentDefinitionService(AgentDefinitionCatalog definitions,
                                  ModelProviderCatalog providers,
                                  AgentDefaults defaults) {
        this.definitions = definitions;
        this.validator = new ModelSelectionValidator(providers);
        this.defaults = defaults;
    }

    public AgentDefinition find(TenancyContext context) {
        requireContext(context);
        AgentDefinition definition = find(context.session().scope());
        validator.require(definition.defaultModel());
        return definition;
    }

    /**
     * 读取当前定义；不校验默认模型，让 Session override 可以在默认值失效时继续使用。
     * 生效选择由 {@code AgentRuntimeConfig} 统一校验；不校验归属，调用方负责。
     */
    public AgentDefinition find(SessionScope scope) {
        return definitions.find(scope.tenantId(), scope.principalId(), scope.agentId())
                .orElseGet(() -> new AgentDefinition(
                        scope.tenantId(), scope.principalId(), scope.agentId(),
                        defaults.model(), "", ""));
    }

    /** 只更新已有 Agent；ids 必须与当前上下文一致。 */
    public AgentDefinition update(TenancyContext context, AgentDefinition definition) {
        requireContext(context);
        SessionScope scope = context.session().scope();
        if (!definition.tenantId().equals(scope.tenantId())
                || !definition.principalId().equals(scope.principalId())
                || !definition.agentId().equals(scope.agentId())) {
            throw new TenancyAccessException("AgentDefinition 不属于该上下文");
        }
        validator.require(definition.defaultModel());
        definitions.save(definition);
        return definition;
    }

    /** 没有 AgentDefinition 行时的默认定义；不含 I/O。 */
    public AgentDefinition defaultDefinition(SessionScope scope) {
        return new AgentDefinition(
                scope.tenantId(), scope.principalId(), scope.agentId(),
                defaults.model(), "", "");
    }

    public ModelSelection defaultModel() {
        return defaults.model();
    }

    /** 入口对象必须彼此一致；Session 也要属于同一 Tenant/Principal/Workspace/Agent。 */
    private static void requireContext(TenancyContext context) {
        TenancyRules.requireRoutable(
                context.tenant(), context.principal(), context.workspace(), context.agent());
        TenancyRules.requireSessionScope(
                context.session(), context.tenant(), context.principal(),
                context.workspace(), context.agent());
    }
}
