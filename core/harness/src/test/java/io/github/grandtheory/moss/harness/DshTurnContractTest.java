package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.adapter.dsh.DshRuntimeFactory;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.adapter.dsh.SameUserLauncher;
import io.github.grandtheory.moss.adapter.filesystem.PosixWorkspaceFiles;
import io.github.grandtheory.moss.application.KernelSubmissionException;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TurnExecutionException;
import io.github.grandtheory.moss.application.TurnService;
import io.github.grandtheory.moss.application.port.AgentRuntimeConfig;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup;
import io.github.grandtheory.moss.application.port.RuntimeLocationLookup.RuntimeLocation;
import io.github.grandtheory.moss.application.port.TurnResult;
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
import io.github.grandtheory.moss.harness.fake.FakeDshMain;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

/** 用脚本化 DSH 进程验证最后一段：注册表 → 工厂 → 子进程 → 终态。 */
class DshTurnContractTest {

    @TempDir
    Path tempDir;

    @Test
    void happyPathReturnsFakeDshText() throws Exception {
        SessionKernelRegistry registry = registry("happy", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));

            TurnResult result = finished.get(10, TimeUnit.SECONDS);
            assertThat(result.succeeded()).isTrue();
            assertThat(result.finalText()).isEqualTo("hello");
            assertThat(result.usage().inputTokens()).isEqualTo(3);
        } finally {
            registry.close();
        }
    }

    @Test
    void errorTurnSurfacesAsFailedResult() throws Exception {
        SessionKernelRegistry registry = registry("error", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));

            TurnResult result = finished.get(10, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(TurnResult.Status.FAILED);
            assertThat(result.error()).isEqualTo("fake failure");
        } finally {
            registry.close();
        }
    }

    @Test
    void eventsAfterPromptAckStillReachTheTurn() throws Exception {
        SessionKernelRegistry registry = registry("ackFirst", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));

            assertThat(finished.get(10, TimeUnit.SECONDS).finalText()).isEqualTo("hello");
        } finally {
            registry.close();
        }
    }

    @Test
    void runtimeResumesBeforePrompt() throws Exception {
        SessionKernelRegistry registry = registry("requireResume", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));

            assertThat(finished.get(10, TimeUnit.SECONDS).succeeded()).isTrue();
        } finally {
            registry.close();
        }
    }

    @Test
    void crashedProcessFailsPromptAndRestartsNextTime() {
        AtomicInteger starts = new AtomicInteger();
        KernelRuntimeFactory counting = sessionId -> {
            starts.incrementAndGet();
            return factory("crash", Duration.ofSeconds(5)).start(sessionId);
        };
        SessionKernelRegistry registry = new SessionKernelRegistry(counting);
        try {
            assertThatThrownBy(() -> registry.prompt(
                    prompt("s_1", "hello", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class);
            assertThatThrownBy(() -> registry.prompt(
                    prompt("s_1", "hello", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class);
            assertThat(starts).hasValue(2);
        } finally {
            registry.close();
        }
    }

    @Test
    void crashAfterPromptAckFailsTheTurnWithoutWaitingForTimeout() throws Exception {
        SessionKernelRegistry registry = registry("crashAfterStart", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));

            TurnResult result = finished.get(5, TimeUnit.SECONDS);
            assertThat(result.status()).isEqualTo(TurnResult.Status.FAILED);
            assertThat(result.error()).contains("关闭");
        } finally {
            registry.close();
        }
    }

    @Test
    void slowInitializeFailsAndClosesProcess() {
        SessionKernelRegistry registry = registry("slowInit", Duration.ofMillis(200));
        try {
            assertThatThrownBy(() -> registry.prompt(
                    prompt("s_1", "hello", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class);
        } finally {
            registry.close();
        }
    }

    @Test
    void hangTimesOutAndClosesRuntime() {
        AtomicInteger starts = new AtomicInteger();
        KernelRuntimeFactory counting = sessionId -> {
            starts.incrementAndGet();
            return factory("hang", Duration.ofSeconds(5)).start(sessionId);
        };
        SessionKernelRegistry registry = new SessionKernelRegistry(counting);
        try {
            TurnService turns = new TurnService(
                    registry, new SequentialIdGenerator(), Duration.ofMillis(200));

            assertThatThrownBy(() -> turns.run(context(), "hello"))
                    .isInstanceOf(TurnExecutionException.class)
                    .hasMessageContaining("超时");

            assertThatThrownBy(() -> turns.run(context(), "again"))
                    .isInstanceOf(TurnExecutionException.class);
            assertThat(starts).hasValue(2);
        } finally {
            registry.close();
        }
    }

    @Test
    void shutdownHonorsOneGraceBudgetWhenRuntimeIgnoresShutdown() throws Exception {
        SessionKernelRegistry registry = registry("ignoreShutdown", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));
            assertThat(finished.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.FINISHED);

            List<Long> pids = fakeDshPids();
            assertThat(pids).isNotEmpty();
            long started = System.nanoTime();
            registry.close(Duration.ofMillis(200));
            long elapsed = System.nanoTime() - started;

            // 旧实现把 grace 用两遍（RPC 再等进程），这里会超过 2s。
            assertThat(elapsed).isLessThan(Duration.ofSeconds(2).toNanos());
            awaitProcessesGone(pids);
        } finally {
            registry.close();
        }
    }

    private static List<Long> fakeDshPids() {
        return ProcessHandle.current().descendants()
                .filter(handle -> handle.info().commandLine()
                        .orElse("").contains(FakeDshMain.class.getName()))
                .map(ProcessHandle::pid)
                .toList();
    }

    private static void awaitProcessesGone(List<Long> pids) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            boolean alive = pids.stream().anyMatch(pid -> ProcessHandle.of(pid)
                    .map(ProcessHandle::isAlive).orElse(false));
            if (!alive) {
                return;
            }
            Thread.sleep(20);
        }
        assertThat(pids).allSatisfy(pid -> assertThat(ProcessHandle.of(pid)
                .map(ProcessHandle::isAlive).orElse(false)).isFalse());
    }

    @Test
    void crashedRuntimeIsReplacedBeforeTheNextTurn() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        KernelRuntimeFactory switching = sessionId -> {
            int attempt = starts.incrementAndGet();
            return factory(attempt == 1 ? "crashAfterStart" : "happy",
                    Duration.ofSeconds(5)).start(sessionId);
        };
        SessionKernelRegistry registry = new SessionKernelRegistry(switching);
        try {
            CompletableFuture<TurnResult> first = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "first", first));
            assertThat(first.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.FAILED);

            CompletableFuture<TurnResult> second = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "second", second));
            TurnResult result = second.get(10, TimeUnit.SECONDS);
            assertThat(result.succeeded()).isTrue();
            assertThat(result.finalText()).isEqualTo("second");
            assertThat(starts).hasValue(2);
        } finally {
            registry.close();
        }
    }

    @Test
    void compactCompletesFromCompactionEnd() throws Exception {
        SessionKernelRegistry registry = registry("happy", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));
            finished.get(10, TimeUnit.SECONDS);

            assertThatCode(() -> registry.compact("s_1")).doesNotThrowAnyException();
        } finally {
            registry.close();
        }
    }

    @Test
    void compactCompletesFromQueryCompletedWhenNoCompactionEnd() throws Exception {
        SessionKernelRegistry registry = registry("queryCompletedOnly", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));
            finished.get(10, TimeUnit.SECONDS);

            assertThatCode(() -> registry.compact("s_1")).doesNotThrowAnyException();
        } finally {
            registry.close();
        }
    }

    @Test
    void compactErrorSurfacesAsFailure() throws Exception {
        SessionKernelRegistry registry = registry("queryError", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));
            finished.get(10, TimeUnit.SECONDS);

            assertThatThrownBy(() -> registry.compact("s_1"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("compaction failed");
        } finally {
            registry.close();
        }
    }

    @Test
    void missingHistoryOnResumeStillStartsTheTurn() throws Exception {
        SessionKernelRegistry registry = registry("resumeMissing", Duration.ofSeconds(5));
        try {
            CompletableFuture<TurnResult> finished = new CompletableFuture<>();
            registry.prompt(prompt("s_1", "hello", finished));

            assertThat(finished.get(10, TimeUnit.SECONDS).finalText()).isEqualTo("hello");
        } finally {
            registry.close();
        }
    }

    @Test
    void nonMissingResumeRejectionFailsStartup() {
        SessionKernelRegistry registry = registry("resumeBroken", Duration.ofSeconds(5));
        try {
            assertThatThrownBy(() -> registry.prompt(
                    prompt("s_1", "hello", new CompletableFuture<>())))
                    .isInstanceOf(KernelSubmissionException.class)
                    .hasMessage("启动 Runtime 失败")
                    .hasRootCauseMessage("JSON-RPC -32000: session is owned by another process");
        } finally {
            registry.close();
        }
    }

    private SessionKernelRegistry registry(String scenario, Duration requestTimeout) {
        return new SessionKernelRegistry(factory(scenario, requestTimeout));
    }

    private DshRuntimeFactory factory(String scenario, Duration requestTimeout) {
        DshSettings settings = settings(scenario, requestTimeout);
        AgentRuntimeConfig config = TestAgentRuntimes.config(
                settings.provider(), settings.model(), settings.resolvedApiKeyEnvName());
        return new DshRuntimeFactory(
                settings, lookup(), TestAgentRuntimes.lookup(config),
                TestAgentRuntimes.providers(config),
                new PosixWorkspaceFiles(tempDir.toAbsolutePath(), settings.baseHome(), false),
                new SameUserLauncher());
    }

    private RuntimeLocationLookup lookup() {
        return sessionId -> Optional.of(location());
    }

    private RuntimeLocation location() {
        Path root = tempDir.resolve("tenants/t_default/principals/p_1").toAbsolutePath();
        return new RuntimeLocation(
                "t_default", "p_1", "ws_p_1", 30000, root,
                root.resolve("workspace"),
                root.resolve("sessions"),
                root.resolve("tmp"),
                root.resolve("home"),
                root.resolve(".dsh-home"),
                root.resolve("session-root.patch.yml"));
    }

    private DshSettings settings(String scenario, Duration requestTimeout) {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(),
                "-cp", System.getProperty("java.class.path"),
                FakeDshMain.class.getName(), scenario);
        return new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                tempDir.resolve("dsh-base").toAbsolutePath(), "XIAOMI_API_KEY",
                requestTimeout, Duration.ofSeconds(2), command);
    }

    private static KernelPort.Prompt prompt(
            String sessionId, String text, CompletableFuture<TurnResult> finished) {
        return new KernelPort.Prompt("t_1", sessionId, "main@p_1", text, finished::complete);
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
                Instant.parse("2026-11-29T08:00:00Z"));
        return new TenancyContext(tenant, principal, workspace, agent, session);
    }
}
