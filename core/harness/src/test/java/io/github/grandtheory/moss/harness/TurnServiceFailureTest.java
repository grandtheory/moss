package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TurnExecutionException;
import io.github.grandtheory.moss.application.TurnService;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

/** 一轮没有终态时，Runtime 必须被关掉，不能把半轮留给下一轮。 */
class TurnServiceFailureTest {

    private static final Instant NOW = Instant.parse("2026-11-29T08:00:00Z");

    @Test
    void timeoutShutsDownRuntime() {
        HangingRuntime runtime = new HangingRuntime();
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> runtime);
        try {
            TurnService turns = new TurnService(
                    registry, new SequentialIdGenerator(), Duration.ofMillis(100));

            assertThatThrownBy(() -> turns.run(context(), "hello"))
                    .isInstanceOf(TurnExecutionException.class)
                    .hasMessageContaining("超时");
            assertThat(runtime.shutDown()).isTrue();
        } finally {
            registry.close();
        }
    }

    @Test
    void interruptionShutsDownRuntime() throws Exception {
        HangingRuntime runtime = new HangingRuntime();
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> runtime);
        try {
            TurnService turns = new TurnService(
                    registry, new SequentialIdGenerator(), Duration.ofSeconds(10));
            Thread worker = new Thread(() -> {
                try {
                    turns.run(context(), "hello");
                } catch (RuntimeException expected) {
                    // 中断是预期路径
                }
            });

            worker.start();
            assertThat(runtime.awaitPrompt(2)).isTrue();
            worker.interrupt();
            worker.join(2_000);

            assertThat(worker.isAlive()).isFalse();
            assertThat(runtime.shutDown()).isTrue();
        } finally {
            registry.close();
        }
    }

    @Test
    void cancelledBeforePromptDoesNotStartRuntime() throws Exception {
        HangingRuntime runtime = new HangingRuntime();
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> runtime);
        try {
            TurnService turns = new TurnService(
                    registry, new SequentialIdGenerator(), Duration.ofSeconds(2));
            assertThatThrownBy(() -> turns.run(context(), "hello", event -> {
            }, null, () -> true))
                    .isInstanceOf(TurnExecutionException.class)
                    .hasMessageContaining("cancelled");
            assertThat(runtime.awaitPrompt(0)).isFalse();
        } finally {
            registry.close();
        }
    }

    private static TenancyContext context() {
        Tenant tenant = new Tenant("t_default", "Default", TenantStatus.ACTIVE);
        Principal principal = new Principal(
                "p_1", "t_default", PrincipalKind.HUMAN, null, "Alice",
                30000, PrincipalStatus.ACTIVE);
        Workspace workspace = new Workspace(
                "ws_p_1", "t_default", "p_1",
                Workspace.relativePathFor("t_default", "p_1"), WorkspaceStatus.ACTIVE);
        Agent agent = new Agent(
                "main@p_1", "t_default", "p_1", AgentKind.MAIN, "main", AgentStatus.ACTIVE);
        Session session = new Session(
                "s_1",
                new SessionScope("t_default", "p_1", "ws_p_1", "main@p_1"),
                SessionStatus.ACTIVE,
                NOW);
        return new TenancyContext(tenant, principal, workspace, agent, session);
    }

    private static final class HangingRuntime implements KernelRuntime {

        private final CountDownLatch promptEntered = new CountDownLatch(1);
        private final AtomicBoolean shutDown = new AtomicBoolean();

        @Override
        public void begin(String runId, TurnObserver observer) {
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            promptEntered.countDown();
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
            shutDown.set(true);
        }

        @Override
        public void reset() {
        }

        boolean awaitPrompt(long seconds) throws InterruptedException {
            return promptEntered.await(seconds, TimeUnit.SECONDS);
        }

        boolean shutDown() {
            return shutDown.get();
        }
    }
}
