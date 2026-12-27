package io.github.grandtheory.moss.portal.host;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.PrincipalContext;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryPortalEventStore;
import io.github.grandtheory.moss.portal.config.MossPortalProperties;

class HostManagerTest {

    @Test
    void startsOnceReusesAndStopsWithoutLeavingState() throws Exception {
        InMemoryPortalEventStore events = new InMemoryPortalEventStore();
        FakeLauncher launcher = new FakeLauncher();
        HostManager manager = new HostManager(
                launcher, properties(Duration.ofMinutes(30), Duration.ofMinutes(1)), audit(events));
        try {
            PrincipalContext identity = identity();
            manager.ensureStarted(identity, location());
            awaitState(manager, "p_test", HostState.READY);
            manager.ensureStarted(identity, location());
            awaitState(manager, "p_test", HostState.READY);

            assertThat(launcher.launched).hasValue(1);
            manager.stop("p_test", "test");
            assertThat(manager.status("p_test").state()).isEqualTo(HostState.NEW);
            assertThat(events.events())
                    .extracting(event -> event.type())
                    .contains(PortalEventType.HOST_STARTED, PortalEventType.HOST_STOPPED);
        } finally {
            manager.close();
        }
    }

    @Test
    void capacityRejectionIsVisibleAsFailedNotNew() throws Exception {
        InMemoryPortalEventStore events = new InMemoryPortalEventStore();
        FakeLauncher launcher = new FakeLauncher();
        HostManager manager = new HostManager(
                launcher,
                properties(Duration.ofMinutes(30), Duration.ofMinutes(1), 1),
                audit(events));
        try {
            manager.ensureStarted(identity("p_first"), location());
            awaitState(manager, "p_first", HostState.READY);

            HostStatus rejected = manager.ensureStarted(identity("p_second"), location());

            assertThat(rejected.state()).isEqualTo(HostState.FAILED);
            assertThat(rejected.reason()).isEqualTo("capacity");
            assertThat(manager.status("p_second").state()).isEqualTo(HostState.FAILED);
            assertThat(events.events())
                    .anySatisfy(event -> {
                        assertThat(event.type()).isEqualTo(PortalEventType.HOST_START_FAILED);
                        assertThat(event.detail()).isEqualTo("capacity");
                    });
            assertThat(launcher.launched).hasValue(1);

            // 重试仍满：不能因为 map 里已有 FAILED 占位就绕过 max-active。
            HostStatus retried = manager.ensureStarted(identity("p_second"), location());
            assertThat(retried.state()).isEqualTo(HostState.FAILED);
            assertThat(retried.reason()).isEqualTo("capacity");
            assertThat(launcher.launched).hasValue(1);
        } finally {
            manager.close();
        }
    }

    @Test
    void reapsAnIdleHost() throws Exception {
        InMemoryPortalEventStore events = new InMemoryPortalEventStore();
        FakeLauncher launcher = new FakeLauncher();
        // 回收线程的最小周期是 1s，所以这里用 1s 周期 + 100ms 空闲窗口。
        HostManager manager = new HostManager(
                launcher, properties(Duration.ofMillis(100), Duration.ofSeconds(1)), audit(events));
        try {
            manager.ensureStarted(identity(), location());
            awaitState(manager, "p_test", HostState.READY);
            awaitState(manager, "p_test", HostState.NEW, Duration.ofSeconds(3));
            assertThat(events.events())
                    .extracting(event -> event.type())
                    .contains(PortalEventType.HOST_IDLE_REAPED);
        } finally {
            manager.close();
        }
    }

    private static void awaitState(
            HostManager manager, String principalId, HostState expected) throws Exception {
        awaitState(manager, principalId, expected, Duration.ofSeconds(2));
    }

    private static void awaitState(
            HostManager manager, String principalId, HostState expected, Duration timeout)
            throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (manager.status(principalId).state() == expected) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("Host 未进入 " + expected + ": "
                + manager.status(principalId).state());
    }

    private static PortalAuditService audit(InMemoryPortalEventStore events) {
        AtomicInteger ids = new AtomicInteger();
        return new PortalAuditService(
                events, prefix -> prefix + ids.incrementAndGet(),
                () -> Instant.parse("2026-12-05T00:00:00Z"));
    }

    private static PrincipalContext identity() {
        return identity("p_test");
    }

    private static PrincipalContext identity(String principalId) {
        Tenant tenant = new Tenant("t_default", "Default", TenantStatus.ACTIVE);
        Principal principal = new Principal(
                principalId, "t_default", PrincipalKind.HUMAN, null,
                "林知远", 30001, PrincipalStatus.ACTIVE);
        Workspace workspace = new Workspace(
                "ws_" + principalId, "t_default", principalId,
                Workspace.relativePathFor("t_default", principalId), WorkspaceStatus.ACTIVE);
        Agent agent = new Agent(
                "main@" + principalId, "t_default", principalId, AgentKind.MAIN,
                "Moss", AgentStatus.ACTIVE);
        return new PrincipalContext(tenant, principal, workspace, agent);
    }

    private static MossPortalProperties properties(Duration idle, Duration reap) {
        return properties(idle, reap, 5);
    }

    private static MossPortalProperties properties(
            Duration idle, Duration reap, int maxActive) {
        Path tmp = Path.of("/tmp");
        return new MossPortalProperties(
                "t_default", "Default", "prn_test", "moss", "moss",
                "http://localhost:8080", Duration.ofDays(7),
                new MossPortalProperties.Host(
                        "moss-web", List.of("dsh"), tmp, tmp, tmp,
                        "127.0.0.1", 0, idle, reap, Duration.ofSeconds(2),
                        List.of(), maxActive, 2),
                new MossPortalProperties.Storage(tmp, "off"),
                new MossPortalProperties.Dsh(
                        null, null, null, null, tmp, null, null, null, List.of()),
                new MossPortalProperties.Db(null, null, null, 10),
                new MossPortalProperties.Android(null, List.of()),
                new MossPortalProperties.ToolGuard(
                        false, false, Duration.ofMinutes(5), null),
                null
            );
    }

    private static RuntimeLocation location() {
        Path root = Path.of("/tmp");
        return new RuntimeLocation(
                "t_default", "p_test", "w_test", 30001,
                root, root.resolve("workspace"), root.resolve("sessions"),
                root.resolve("tmp"), root.resolve("home"), root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }

    private static final class FakeLauncher implements HostLauncher {

        private final AtomicInteger launched = new AtomicInteger();

        @Override
        public HostRuntime launch(
                PrincipalContext identity, RuntimeLocation location, boolean guardEnabled) {
            launched.incrementAndGet();
            return new HostRuntime(null, null, null);
        }

        @Override
        public void stop(HostRuntime runtime) {
            // 测试不持有真实进程。
        }
    }
}
