package io.github.grandtheory.moss.portal.localagent;

import java.util.regex.Pattern;

import cn.grandtheory.lattice.sdk.model.AgentProfile;
import io.github.grandtheory.moss.application.AgentCatalogService;

/** 每 Principal 的 Main Agent Lattice 身份与固定资料；不含用户敏感数据/凭据。 */
public final class MainAgentProfileFactory {

    public static final String AGENT_TYPE = "moss.main-agent";
    public static final String PROJECT_AGENT_TYPE = "moss.project-agent";
    public static final String RUNTIME_REF = "moss-portal";
    public static final String DISPLAY_NAME = "Moss Main Agent";
    public static final String DESCRIPTION =
            "Moss 用户主 Agent 的 Lattice 网络身份，用于以该用户身份只读访问其本地 Project Agent。";
    public static final String INSTRUCTIONS = """
            # Moss Main Agent（moss.main-agent）

            本节点是 Moss 用户主 Agent 的 Lattice 网络身份。v47 只作为只读调用本地 Project Agent 的来源身份，
            不提供入站业务 operation，也不承载本地项目/会话数据。
            """;
    private static final Pattern VALID_AGENT_ID = Pattern.compile("[A-Za-z0-9_.@-]{1,128}");

    public String agentId(String principalId) {
        if (principalId == null || principalId.isBlank()) {
            throw new IllegalArgumentException("principalId must not be blank");
        }
        String agentId = AgentCatalogService.mainAgentId(principalId);
        if (!VALID_AGENT_ID.matcher(agentId).matches()) {
            throw new IllegalArgumentException("main agent id is not valid for Lattice");
        }
        return agentId;
    }

    public AgentProfile profile(String principalId) {
        return AgentProfile.builder(agentId(principalId), AGENT_TYPE)
                .runtimeRef(RUNTIME_REF)
                .displayName(DISPLAY_NAME)
                .description(DESCRIPTION)
                .instructions(INSTRUCTIONS)
                .build();
    }
}
