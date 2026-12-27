package io.github.grandtheory.moss.portal.localagent;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;

import cn.grandtheory.lattice.sdk.model.AgentDescriptor;
import io.github.grandtheory.moss.application.audit.PortalEventType;

class MainAgentNodeManagerTest {

    @Test
    void eachPrincipalGetsIndependentNodeAndAdminCredentialRotation() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            try (MainAgentNodeManager.NodeLease alice = runtime.nodeManager.acquire("p_alice")) {
                assertThat(alice.node().isEstablished()).isTrue();
            }
            assertThat(runtime.adminServer.registerAgentIds).containsExactly("main@p_alice");
            assertThat(runtime.adminServer.registerCount.get()).isEqualTo(1);
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
            assertThat(runtime.adminServer.adminHeaders).containsOnly("admin-secret-token");
            assertThat(runtime.nodeFactory.profiles).extracting("agentId")
                    .containsExactly("main@p_alice");
            assertThat(runtime.nodeFactory.profiles).extracting("agentType")
                    .containsExactly("moss.main-agent");
            assertThat(runtime.nodeFactory.tokens).containsExactly("node-token-1");

            runtime.adminServer.rotateToken = "node-token-2";
            try (MainAgentNodeManager.NodeLease bob = runtime.nodeManager.acquire("p_bob")) {
                assertThat(bob.node()).isNotSameAs(runtime.nodeFactory.nodes.get(0));
            }
            assertThat(runtime.nodeFactory.tokens)
                    .containsExactly("node-token-1", "node-token-2");
            assertThat(runtime.adminServer.registerAgentIds)
                    .containsExactly("main@p_alice", "main@p_bob");
            assertThat(runtime.nodeFactory.profiles).extracting("agentId")
                    .containsExactly("main@p_alice", "main@p_bob");

            // 同一 Principal 再次获取复用同一连接，不重复注册/轮换。
            try (MainAgentNodeManager.NodeLease again = runtime.nodeManager.acquire("p_alice")) {
                assertThat(again.node()).isSameAs(runtime.nodeFactory.nodes.get(0));
            }
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(2);
            assertThat(runtime.adminServer.registerCount.get()).isEqualTo(2);

            // 凭据不写审计，配置 toString 不泄漏。
            assertThat(LocalAgentTestSupport.texts(runtime.auditCollector.events,
                    PortalEventType.LOCAL_AGENT_INVOKED)).isEmpty();
            assertThat(runtime.properties.toString())
                    .doesNotContain("caller-secret-token")
                    .doesNotContain("admin-secret-token");
            assertThat(runtime.auditCollector.events).extracting("detail")
                    .allSatisfy(detail -> assertThat(String.valueOf(detail))
                            .doesNotContain("admin-secret-token")
                            .doesNotContain("caller-secret-token")
                            .doesNotContain("node-token"));
        }
    }

    @Test
    void existingMainAgentInstanceIsVerifiedViaDescribeAndRevokedFailsClosed() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            try (MainAgentNodeManager.NodeLease first = runtime.nodeManager.acquire("p_alice")) {
                assertThat(first.node().isEstablished()).isTrue();
            }
            runtime.nodeManager.close();
            caller.descriptors.put("main@p_alice", LocalAgentTestSupport.descriptor(
                    "main@p_alice", "Moss Main Agent", "OFFLINE",
                    MainAgentProfileFactory.AGENT_TYPE, null));
            runtime.adminServer.rotateToken = "node-token-rebuilt";
            MainAgentNodeManager second = new MainAgentNodeManager(
                    runtime.properties, runtime.admin, caller, runtime.nodeFactory);
            try {
                try (MainAgentNodeManager.NodeLease lease = second.acquire("p_alice")) {
                    assertThat(lease.node().isEstablished()).isTrue();
                }
                assertThat(runtime.adminServer.registerCount.get()).isEqualTo(2);
                assertThat(caller.describeCalls).containsExactly("main@p_alice");
                assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(2);
            } finally {
                second.close();
            }

            // 已撤销实例：409 -> describe 发现 revoked，拒绝且不再 rotate。
            runtime.adminServer.rotateToken = "node-token-should-not-issue";
            caller.descriptors.put("main@p_alice", LocalAgentTestSupport.descriptor(
                    "main@p_alice", "Moss Main Agent", "OFFLINE",
                    MainAgentProfileFactory.AGENT_TYPE, Instant.parse("2026-12-27T09:00:00Z")));
            int rotatesBefore = runtime.adminServer.rotateCount.get();
            MainAgentNodeManager third = new MainAgentNodeManager(
                    runtime.properties, runtime.admin, caller, runtime.nodeFactory);
            try {
                assertThatThrownBy(() -> third.acquire("p_alice"))
                        .isInstanceOf(LocalAgentException.class)
                        .extracting("code")
                        .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
                assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(rotatesBefore);
            } finally {
                third.close();
            }
        }
    }

    @Test
    void fatalStopRebuildsOnceThenEntersCooldown() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            try (MainAgentNodeManager.NodeLease lease = runtime.nodeManager.acquire("p_alice")) {
                assertThat(lease.node().isEstablished()).isTrue();
            }
            runtime.nodeFactory.last().stop();
            caller.descriptors.put("main@p_alice", LocalAgentTestSupport.descriptor(
                    "main@p_alice", "Moss Main Agent", "ONLINE",
                    MainAgentProfileFactory.AGENT_TYPE, null));
            runtime.adminServer.rotateToken = "node-token-after-stop";
            try (MainAgentNodeManager.NodeLease rebuilt = runtime.nodeManager.acquire("p_alice")) {
                assertThat(rebuilt.node()).isNotSameAs(runtime.nodeFactory.nodes.get(0));
                assertThat(runtime.nodeFactory.tokens)
                        .containsExactly("node-token-1", "node-token-after-stop");
            }
            runtime.nodeFactory.last().stop();
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.nodeFactory.tokens).hasSize(2);
        }
    }

    @Test
    void idleReaperClosesNodeAndClearsToken() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        LocalAgentPropertiesIdle props = new LocalAgentPropertiesIdle();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                props.properties(), caller)) {
            try (MainAgentNodeManager.NodeLease lease = runtime.nodeManager.acquire("p_alice")) {
                assertThat(lease.node().isEstablished()).isTrue();
            }
            LocalAgentTestSupport.FakeNode node = runtime.nodeFactory.last();
            awaitCondition(() -> runtime.nodeManager.entryCount() == 0 && node.closed, 3000);
            assertThat(node.closed).isTrue();
        }
    }

    private static final class LocalAgentPropertiesIdle {
        io.github.grandtheory.moss.portal.config.LocalAgentProperties properties() {
            return LocalAgentTestSupport.props("http://127.0.0.1:1",
                    Duration.ofSeconds(2), Duration.ofSeconds(2),
                    Duration.ofMillis(200), Duration.ofSeconds(1),
                    Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30));
        }
    }

    @Test
    void ensureInstanceRegistersOnlyAndVerifiesExistingWithoutRotating() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            runtime.nodeManager.ensureInstance("p_alice");
            assertThat(runtime.adminServer.registerAgentIds).containsExactly("main@p_alice");
            assertThat(runtime.adminServer.rotateCount.get()).isZero();
            assertThat(runtime.nodeFactory.nodes).isEmpty();

            caller.descriptors.put("main@p_alice", LocalAgentTestSupport.descriptor(
                    "main@p_alice", "Moss Main Agent", "OFFLINE",
                    MainAgentProfileFactory.AGENT_TYPE, null));
            runtime.nodeManager.ensureInstance("p_alice");
            assertThat(caller.describeCalls).containsExactly("main@p_alice");
            assertThat(runtime.adminServer.rotateCount.get()).isZero();

            caller.descriptors.put("main@p_alice", LocalAgentTestSupport.descriptor(
                    "main@p_alice", "Moss Main Agent", "OFFLINE",
                    MainAgentProfileFactory.AGENT_TYPE, Instant.parse("2026-12-27T09:00:00Z")));
            assertThatThrownBy(() -> runtime.nodeManager.ensureInstance("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.adminServer.rotateCount.get()).isZero();
        }
    }

    @Test
    void stoppedDuringConnectRetriesOnceThenEntersCooldownWithoutExtraRotation()
            throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            runtime.nodeFactory.stopOnStart.set(2);
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
            assertThat(runtime.nodeFactory.nodes).hasSize(2);
            assertThat(runtime.nodeFactory.tokens).containsExactly("node-token-1", "node-token-1");

            // 冷却期内再次请求不得重复轮换或重建。
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
            assertThat(runtime.nodeFactory.nodes).hasSize(2);
        }
    }

    @Test
    void stoppedDuringConnectRetriesOnceAndReusesCredentialOnSuccess() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            runtime.nodeFactory.stopOnStart.set(1);
            try (MainAgentNodeManager.NodeLease lease = runtime.nodeManager.acquire("p_alice")) {
                assertThat(lease.node().isEstablished()).isTrue();
            }
            assertThat(runtime.nodeFactory.nodes).hasSize(2);
            assertThat(runtime.nodeFactory.tokens).containsExactly("node-token-1", "node-token-1");
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);

            runtime.nodeFactory.last().stop();
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
        }
    }

    @Test
    void disabledConfigurationFailsClosedBeforeTouchingLattice() {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        LocalAgentTestSupport.FakeAdminServer server = null;
        MainAgentNodeManager manager = new MainAgentNodeManager(
                LocalAgentTestSupport.disabled(),
                new LocalAgentAdminClient(LocalAgentTestSupport.disabled()), caller,
                new LocalAgentTestSupport.FakeNodeFactory());
        try {
            assertThatThrownBy(() -> manager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.DISABLED);
        } finally {
            manager.close();
        }
    }

    static void awaitCondition(java.util.function.BooleanSupplier condition, long timeoutMs)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(25);
        }
        assertThat(condition.getAsBoolean()).isTrue();
    }

    @Test
    void connectTimeoutEntersCooldownWithoutRotatingAgain() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        LocalAgentTestSupport.FakeAdminServer adminServer = new LocalAgentTestSupport.FakeAdminServer();
        try {
            LocalAgentTestSupport.Runtime runtime = new LocalAgentTestSupport.Runtime(
                    withAdminUrl(LocalAgentTestSupport.props("http://127.0.0.1:1",
                            Duration.ofMillis(120), Duration.ofSeconds(2),
                            Duration.ofMinutes(15), Duration.ofSeconds(30),
                            Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30)),
                            adminServer.baseUrl()), adminServer, caller);
            try (runtime) {
                runtime.nodeFactory.neverEstablishOnCreate.set(1);
                assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                        .isInstanceOf(LocalAgentException.class)
                        .extracting("code")
                        .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
                assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
                assertThat(runtime.nodeFactory.nodes).hasSize(1);
                assertThat(runtime.nodeFactory.last().closed).isTrue();
                assertThat(runtime.nodeFactory.tokens).containsExactly("node-token-1");

                // 冷却期内再次获取不会重新注册/轮换/建节点。
                assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                        .isInstanceOf(LocalAgentException.class)
                        .extracting("code")
                        .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
                assertThat(runtime.adminServer.registerCount.get()).isEqualTo(1);
                assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
                assertThat(runtime.nodeFactory.nodes).hasSize(1);
            }
        } finally {
            adminServer.close();
        }
    }

    @Test
    void stoppedThenSecondConnectTimeoutReusesCredentialAndEntersCooldown() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        LocalAgentTestSupport.FakeAdminServer adminServer = new LocalAgentTestSupport.FakeAdminServer();
        try {
            LocalAgentTestSupport.Runtime runtime = new LocalAgentTestSupport.Runtime(
                    withAdminUrl(LocalAgentTestSupport.props("http://127.0.0.1:1",
                            Duration.ofMillis(120), Duration.ofSeconds(2),
                            Duration.ofMinutes(15), Duration.ofSeconds(30),
                            Duration.ofSeconds(15), Duration.ofSeconds(15), Duration.ofSeconds(30)),
                            adminServer.baseUrl()), adminServer, caller);
            try (runtime) {
                runtime.nodeFactory.stopOnStart.set(1);
                runtime.nodeFactory.hangAfterFirstCreate = true;
                assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                        .isInstanceOf(LocalAgentException.class)
                        .extracting("code")
                        .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
                assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
                assertThat(runtime.nodeFactory.nodes).hasSize(2);
                assertThat(runtime.nodeFactory.tokens)
                        .containsExactly("node-token-1", "node-token-1");
                assertThat(runtime.nodeFactory.nodes.get(0).closed).isTrue();
                assertThat(runtime.nodeFactory.nodes.get(1).closed).isTrue();

                assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                        .isInstanceOf(LocalAgentException.class)
                        .extracting("code")
                        .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
                assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(1);
                assertThat(runtime.nodeFactory.nodes).hasSize(2);
            }
        } finally {
            adminServer.close();
        }
    }

    private static io.github.grandtheory.moss.portal.config.LocalAgentProperties withAdminUrl(
            io.github.grandtheory.moss.portal.config.LocalAgentProperties p, String url) {
        return new io.github.grandtheory.moss.portal.config.LocalAgentProperties(p.enabled(),
                new io.github.grandtheory.moss.portal.config.LocalAgentProperties.Lattice(url,
                        p.lattice().gatewayUrl(), p.lattice().callerToken(),
                        p.lattice().adminToken()),
                p.connectTimeout(), p.requestTimeout(), p.nodeIdle(), p.nodeReapInterval(),
                p.stream());
    }

    @Test
    void stoppedThenAdminFailureEntersCooldownWithoutExtraAdminCalls() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            try (MainAgentNodeManager.NodeLease lease = runtime.nodeManager.acquire("p_alice")) {
                assertThat(lease.node().isEstablished()).isTrue();
            }
            runtime.nodeFactory.last().stop();
            runtime.adminServer.registerStatus.set(500);
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            int registersAfterFailure = runtime.adminServer.registerCount.get();
            int rotatesAfterFailure = runtime.adminServer.rotateCount.get();
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.adminServer.registerCount.get()).isEqualTo(registersAfterFailure);
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(rotatesAfterFailure);
        }
    }

    @Test
    void stoppedThenCreateFailureEntersCooldownWithoutExtraRotation() throws Exception {
        LocalAgentTestSupport.FakeCaller caller = new LocalAgentTestSupport.FakeCaller();
        try (LocalAgentTestSupport.Runtime runtime = LocalAgentTestSupport.Runtime.create(
                LocalAgentTestSupport.props("http://127.0.0.1:1"), caller)) {
            try (MainAgentNodeManager.NodeLease lease = runtime.nodeManager.acquire("p_alice")) {
                assertThat(lease.node().isEstablished()).isTrue();
            }
            runtime.nodeFactory.last().stop();
            caller.descriptors.put("main@p_alice", LocalAgentTestSupport.descriptor(
                    "main@p_alice", "Moss Main Agent", "ONLINE",
                    MainAgentProfileFactory.AGENT_TYPE, null));
            runtime.nodeFactory.failCreate = true;
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            int rotatesAfterFailure = runtime.adminServer.rotateCount.get();
            assertThatThrownBy(() -> runtime.nodeManager.acquire("p_alice"))
                    .isInstanceOf(LocalAgentException.class)
                    .extracting("code")
                    .isEqualTo(LocalAgentErrorCode.UNAVAILABLE);
            assertThat(runtime.adminServer.rotateCount.get()).isEqualTo(rotatesAfterFailure);
        }
    }
}
