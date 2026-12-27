package io.github.grandtheory.moss.portal.localagent;

import java.util.function.Supplier;

import cn.grandtheory.lattice.sdk.model.AgentProfile;

@FunctionalInterface
public interface MainAgentNodeFactory {

    MainAgentNode create(AgentProfile profile, Supplier<String> credentialToken);
}
