package io.github.grandtheory.moss.projectagent;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.projectagent.config.ProjectAgentConfig;
import io.github.grandtheory.moss.projectagent.support.ProjectAgentTestSupport;

/** T2/T6/T8：ProjectAgentRuntime 通过注入的 SDK WebSocketTransport 完成装配、连接与优雅关闭。 */
class ProjectAgentRuntimeTest {

    @TempDir
    Path tempDir;

    @Test
    void startsWithLatticeSdkConnectsAndClosesGracefully() throws Exception {
        ProjectAgentLatticeNodeTest.FakeTransport transport =
                new ProjectAgentLatticeNodeTest.FakeTransport();
        ProjectAgentConfig config = ProjectAgentConfig.parse(new String[]{
                "--tenant", "t_default", "--account", "alice",
                "--tenant-name", "Default", "--account-provider", "cli",
                "--storage-root", tempDir.resolve("runtime").toString(),
                "--file-isolation", "off",
                "--agent-id", "agent-project-runtime",
                "--agent-network-ws-url", "ws://127.0.0.1:18091/ws/agent-gateway",
                "--agent-description", "Runtime 装配测试",
                "--agent-instructions", "# Runtime 说明",
                "--health-port", "0"
        }, Map.of("MOSS_PROJECT_AGENT_TOKEN", "runtime-token"));
        ProjectAgentRuntime runtime = ProjectAgentRuntime.start(config, transport,
                Duration.ofMillis(10), Duration.ofMillis(40), false, Duration.ofSeconds(5));
        try {
            assertThat(transport.connections).hasSize(1);
            assertThat(transport.tokens.getFirst()).isEqualTo("runtime-token");
            transport.open(0);
            Map<String, Object> hello = transport.sent().getFirst();
            assertThat(hello).containsEntry("type", "hello")
                    .containsEntry("agentId", "agent-project-runtime")
                    .containsEntry("agentType", "moss.project-agent")
                    .containsEntry("description", "Runtime 装配测试");
            transport.frame(0, helloAck("conn-runtime", 1));
            ProjectAgentTestSupport.awaitCondition(runtime.node()::isEstablished, 2000,
                    "runtime node established");
            assertThat(runtime.node().connectionId()).isEqualTo("conn-runtime");
            assertThat(runtime.node().epoch()).isEqualTo(1L);
            assertThat(runtime.healthServer()).isNotNull();
            assertThat(runtime.healthServer().boundPort()).isPositive();
            assertThat(runtime.config().agentId()).isEqualTo("agent-project-runtime");
        } finally {
            runtime.close();
        }
        assertThat(runtime.isClosing()).isTrue();
        assertThat(runtime.node().isEstablished()).isFalse();
    }

    private static Map<String, Object> helloAck(String connectionId, long epoch) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("v", 1);
        frame.put("type", "hello.ack");
        frame.put("connectionId", connectionId);
        frame.put("epoch", epoch);
        frame.put("heartbeatIntervalMs", 60_000L);
        frame.put("heartbeatTimeoutMs", 120_000L);
        frame.put("serverTime", Instant.now().toString());
        frame.put("protocolVersion", "v1");
        return frame;
    }
}
