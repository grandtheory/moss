package io.github.grandtheory.moss.network.service.config;

import io.github.grandtheory.moss.network.service.application.GatewayService;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.stereotype.Component;

@Component
public class GatewayBootstrap implements ApplicationRunner {
    private static final Logger log = LoggerFactory.getLogger(GatewayBootstrap.class);
    private final GatewayService gateways;
    private final AgentNetworkProperties properties;

    public GatewayBootstrap(GatewayService gateways, AgentNetworkProperties properties) {
        this.gateways = gateways;
        this.properties = properties;
    }

    @Override
    public void run(ApplicationArguments args) {
        String gatewayId = properties.getGatewayId();
        if (gatewayId == null || gatewayId.isBlank()) {
            throw new IllegalStateException("moss.agent-network.gateway-id is required");
        }
        gateways.cleanupStaleConnections();
        gateways.register(gatewayId, "v1", properties.getGatewayEndpoint(),
                Map.of("streams", "v1"), Map.of());
        log.info("agent network gateway registered: {}", gatewayId);
    }
}
