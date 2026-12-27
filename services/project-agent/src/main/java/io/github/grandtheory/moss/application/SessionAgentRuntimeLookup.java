package io.github.grandtheory.moss.application;

import java.util.Optional;

import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.AgentRuntimeLookup;
import io.github.grandtheory.moss.application.port.ModelProviderCatalog;
import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelProvider;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.Session;

/** 按 session 解析默认配置 + Session 覆盖；任何缺失都在启动前失败。 */
public final class SessionAgentRuntimeLookup implements AgentRuntimeLookup {

    private final SessionStore sessions;
    private final AgentDefinitionService definitions;
    private final SessionModelSelectionStore selections;
    private final ModelProviderCatalog providers;

    public SessionAgentRuntimeLookup(SessionStore sessions,
                                     AgentDefinitionService definitions,
                                     SessionModelSelectionStore selections,
                                     ModelProviderCatalog providers) {
        this.sessions = sessions;
        this.definitions = definitions;
        this.selections = selections;
        this.providers = providers;
    }

    @Override
    public Optional<AgentRuntimeConfig> find(String sessionId) {
        Optional<Session> stored = sessions.find(sessionId);
        if (stored.isEmpty()) {
            return Optional.empty();
        }
        Session session = stored.get();
        AgentDefinition definition = definitions.find(session.scope());
        ModelSelection selection = selections.find(sessionId)
                .orElse(definition.defaultModel());
        ModelProvider provider = providers.find(selection.providerId())
                .orElseThrow(() -> new IllegalStateException(
                        "Session 选择的 provider 不在全局目录: " + selection.providerId()));
        return Optional.of(new AgentRuntimeConfig(definition, selection, provider));
    }
}
