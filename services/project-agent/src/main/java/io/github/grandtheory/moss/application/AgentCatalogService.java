package io.github.grandtheory.moss.application;

import java.util.List;

import io.github.grandtheory.moss.application.port.AgentCatalog;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.TenancyAccessException;

/** Principal → 可用 Agent。主 Agent 的 id 由 Principal 决定，稳定可推导。 */
public final class AgentCatalogService {

    private final AgentCatalog agents;

    public AgentCatalogService(AgentCatalog agents) {
        this.agents = agents;
    }

    /** 主 Agent 的 id：{@code main@<principalId>}。 */
    public static String mainAgentId(String principalId) {
        return "main@" + principalId;
    }

    /** 找到或创建 Principal 的主 Agent。 */
    public Agent ensureMain(Principal principal) {
        String agentId = mainAgentId(principal.principalId());
        return agents.find(principal.tenantId(), agentId).orElseGet(() -> {
            Agent created = new Agent(
                    agentId, principal.tenantId(), principal.principalId(),
                    AgentKind.MAIN, "main", AgentStatus.ACTIVE);
            agents.save(created);
            return agents.find(principal.tenantId(), agentId)
                    .orElseThrow(() -> new IllegalStateException(
                            "保存后未能读回 Agent: " + agentId));
        });
    }

    /** 读取可用 Agent，并校验它属于这个 Principal。 */
    public Agent requireActive(Principal principal, String agentId) {
        return agents.find(principal.tenantId(), agentId)
                .filter(agent -> agent.principalId().equals(principal.principalId()))
                .filter(Agent::active)
                .orElseThrow(() -> new TenancyAccessException(
                        "Agent 不存在、已停用或不属于该 Principal: " + agentId));
    }

    public List<Agent> list(Principal principal) {
        return agents.listByPrincipal(principal.tenantId(), principal.principalId());
    }
}
