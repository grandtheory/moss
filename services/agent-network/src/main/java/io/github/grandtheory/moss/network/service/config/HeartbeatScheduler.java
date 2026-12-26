package io.github.grandtheory.moss.network.service.config;

import io.github.grandtheory.moss.network.service.adapter.gateway.HeartbeatMonitor;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class HeartbeatScheduler {
    private final HeartbeatMonitor monitor;

    public HeartbeatScheduler(HeartbeatMonitor monitor) {
        this.monitor = monitor;
    }

    @Scheduled(fixedDelayString = "${moss.agent-network.heartbeat-sweep-ms:1000}")
    public void sweep() {
        monitor.sweep();
    }
}
