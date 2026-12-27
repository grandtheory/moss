package io.github.grandtheory.moss.portal.localagent;

import java.time.Duration;
import java.util.function.Supplier;

import cn.grandtheory.lattice.sdk.model.AgentProfile;
import cn.grandtheory.lattice.sdk.node.LatticeNode;
import io.github.grandtheory.moss.portal.config.LocalAgentProperties;

/** 生产节点工厂：构造真实 SDK LatticeNode 出站 WSS（默认空 catalog、无入站业务 command）。 */
public final class SdkMainAgentNodeFactory implements MainAgentNodeFactory {

    private final LocalAgentProperties properties;

    public SdkMainAgentNodeFactory(LocalAgentProperties properties) {
        this.properties = properties;
    }

    @Override
    public MainAgentNode create(AgentProfile profile, Supplier<String> credentialToken) {
        if (!properties.usable()) {
            throw LocalAgentException.disabled();
        }
        try {
            LatticeNode node = LatticeNode.builder()
                    .gatewayUrl(properties.lattice().gatewayUrl())
                    .credential(() -> credentialToken.get())
                    .profile(profile)
                    .invokeTimeout(properties.requestTimeout())
                    .reconnect(Duration.ofSeconds(1), Duration.ofSeconds(30), true)
                    .build();
            return new SdkMainAgentNode(node);
        } catch (RuntimeException invalid) {
            throw LocalAgentException.unavailable("Main Agent 节点无法建立");
        }
    }
}
