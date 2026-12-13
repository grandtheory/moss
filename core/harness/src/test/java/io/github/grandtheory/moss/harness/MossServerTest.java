package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.github.grandtheory.moss.adapter.dsh.DshSettings;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.TenancyContext;
import io.github.grandtheory.moss.application.TurnExecutionException;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.AgentDefinition;
import io.github.grandtheory.moss.domain.ModelSelection;
import io.github.grandtheory.moss.domain.TenancyAccessException;
import io.github.grandtheory.moss.harness.fake.FakeDshMain;

/** T1/T2/T3/T4/T5/T6：宿主入口、并发、idle、stop、优雅停机与 health。 */
class MossServerTest {

    @TempDir
    Path tempDir;

    private final AtomicInteger sequence = new AtomicInteger();
    private Path lastStorage;

    @Test
    void twoPrincipalsKeepTheirOwnRuntimeAcrossTurns() throws IOException {
        try (MossAssembly assembly = assembly("record", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext alice = server.enter("t_default", "cli", "alice", "Alice");
            TenancyContext bob = server.enter("t_default", "cli", "bob", "Bob");
            assembly.definitions().save(definition(alice, "Alice persona"));
            assembly.definitions().save(definition(bob, "Bob persona"));

            assertThat(server.submit(alice, "a1").finalText()).isEqualTo("a1");
            assertThat(server.submit(alice, "a2").finalText()).isEqualTo("a2");
            assertThat(server.submit(bob, "b1").finalText()).isEqualTo("b1");
            assertThat(server.submit(bob, "b2").finalText()).isEqualTo("b2");

            MossServer.Health health = server.health();
            assertThat(health.storesOk()).isTrue();
            assertThat(health.runtimes()).isEqualTo(2);
            assertThat(health.inFlightTurns()).isZero();
            assertThat(health.closing()).isFalse();

            assertThat(Files.readString(patchFor(alice)))
                    .contains("personaPrefix: \"Alice persona\"")
                    .doesNotContain("Bob persona");
            assertThat(Files.readString(patchFor(bob)))
                    .contains("personaPrefix: \"Bob persona\"")
                    .doesNotContain("Alice persona");
        }
    }

    @Test
    void crossSessionTurnsRunInParallelAndSameSessionIsBusy() throws Exception {
        try (MossAssembly assembly = assembly("hang", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext alice = server.enter("t_default", "cli", "alice", "Alice");
            TenancyContext bob = server.enter("t_default", "cli", "bob", "Bob");

            CompletableFuture<TurnResult> first = CompletableFuture.supplyAsync(
                    () -> server.submit(alice, "a"));
            awaitHealth(server, 1, 1);

            CompletableFuture<TurnResult> second = CompletableFuture.supplyAsync(
                    () -> server.submit(bob, "b"));
            awaitHealth(server, 2, 2);
            assertThat(first.isDone()).isFalse();
            assertThat(second.isDone()).isFalse();

            assertThatThrownBy(() -> server.submit(alice, "busy"))
                    .isInstanceOf(TurnExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);

            server.stop(alice);
            server.stop(bob);
            assertThat(first.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.STOPPED);
            assertThat(second.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.STOPPED);
        }
    }

    @Test
    void busyRejectionDoesNotCloseTheFirstTurnAndItCompletes() throws Exception {
        try (MossAssembly assembly = assembly("recordSlow", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext alice = server.enter("t_default", "cli", "alice", "Alice");
            TenancyContext bob = server.enter("t_default", "cli", "bob", "Bob");

            CompletableFuture<TurnResult> first = CompletableFuture.supplyAsync(
                    () -> server.submit(alice, "a"));
            awaitHealth(server, 1, 1);
            CompletableFuture<TurnResult> second = CompletableFuture.supplyAsync(
                    () -> server.submit(bob, "b"));
            awaitHealth(server, 2, 2);

            assertThatThrownBy(() -> server.submit(alice, "busy"))
                    .isInstanceOf(TurnExecutionException.class)
                    .hasCauseInstanceOf(IllegalStateException.class);

            release(alice);
            release(bob);
            TurnResult firstResult = first.get(5, TimeUnit.SECONDS);
            TurnResult secondResult = second.get(5, TimeUnit.SECONDS);
            assertThat(firstResult.status()).isEqualTo(TurnResult.Status.FINISHED);
            assertThat(firstResult.finalText()).isEqualTo("a");
            assertThat(secondResult.status()).isEqualTo(TurnResult.Status.FINISHED);
            assertThat(secondResult.finalText()).isEqualTo("b");
        }
    }

    @Test
    void idleReapThenNextTurnResumes() throws IOException {
        try (MossAssembly assembly = assembly("record", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(server.submit(context, "first").succeeded()).isTrue();

            int reaped = assembly.registry().reapIdle(Instant.now().plusSeconds(120));
            assertThat(reaped).isEqualTo(1);
            assertThat(server.health().runtimes()).isZero();

            assertThat(server.submit(context, "second").succeeded()).isTrue();

            String log = Files.readString(invocationLog());
            assertThat(count(log, "initialize")).isEqualTo(2);
            assertThat(count(log, "resume " + context.session().sessionId())).isEqualTo(2);
        }
    }

    @Test
    void stopIdleKeepsSessionAndResumes() throws IOException {
        try (MossAssembly assembly = assembly("record", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(server.submit(context, "first").succeeded()).isTrue();

            server.stop(context);
            server.stop(context);
            assertThat(context.session().resumable()).isTrue();
            assertThat(server.health().runtimes()).isZero();

            TenancyContext resumed = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(resumed.session().sessionId()).isEqualTo(context.session().sessionId());
            assertThat(server.submit(resumed, "second").succeeded()).isTrue();

            String log = Files.readString(invocationLog());
            assertThat(count(log, "initialize")).isEqualTo(2);
            assertThat(count(log, "resume " + context.session().sessionId())).isEqualTo(2);
        }
    }

    @Test
    void stopInFlightTurnReturnsStopped() throws Exception {
        try (MossAssembly assembly = assembly("hang", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");

            CompletableFuture<TurnResult> turn = CompletableFuture.supplyAsync(
                    () -> server.submit(context, "hang"));
            awaitHealth(server, 1, 1);

            server.stop(context);
            server.stop(context);

            assertThat(turn.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.STOPPED);
            assertThat(server.health().runtimes()).isZero();
            assertThat(server.health().inFlightTurns()).isZero();
            TenancyContext resumed = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(resumed.session().sessionId()).isEqualTo(context.session().sessionId());
        }
    }

    @Test
    void endSessionInFlightStopsTurnAndRejectsOldContext() throws Exception {
        try (MossAssembly assembly = assembly("hang", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");

            CompletableFuture<TurnResult> turn = CompletableFuture.supplyAsync(
                    () -> server.submit(context, "hang"));
            awaitHealth(server, 1, 1);

            server.endSession(context);

            assertThat(turn.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.STOPPED);
            assertThatThrownBy(() -> server.submit(context, "again"))
                    .isInstanceOf(TenancyAccessException.class);

            TenancyContext next = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(next.session().sessionId()).isNotEqualTo(context.session().sessionId());
            assertThat(server.health().runtimes()).isZero();
        }
    }

    @Test
    void endSessionRejectsOldContextAndStartsNewSession() {
        try (MossAssembly assembly = assembly("record", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(server.submit(context, "first").succeeded()).isTrue();

            server.endSession(context);

            assertThatThrownBy(() -> server.submit(context, "again"))
                    .isInstanceOf(TenancyAccessException.class);

            TenancyContext next = server.enter("t_default", "cli", "alice", "Alice");
            assertThat(next.session().sessionId()).isNotEqualTo(context.session().sessionId());
            assertThat(server.submit(next, "fresh").succeeded()).isTrue();
        }
    }

    @Test
    void closeWaitsForInFlightTurnWithinGrace() throws Exception {
        try (MossAssembly assembly = assembly("ackFirst", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");

            CompletableFuture<TurnResult> turn = CompletableFuture.supplyAsync(
                    () -> server.submit(context, "slow"));
            awaitHealth(server, 1, 1);

            server.close(Duration.ofSeconds(2));

            assertThat(turn.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.FINISHED);
            assertThat(server.health().closing()).isTrue();
            assertThat(server.health().runtimes()).isZero();
            assertThatThrownBy(() -> server.submit(context, "after"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closing");
            assertThatThrownBy(() -> server.enter("t_default", "cli", "alice", "Alice"))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closing");
            assertThatThrownBy(() -> server.stop(context))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closing");
            assertThatThrownBy(() -> server.endSession(context))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("closing");
        }
    }

    @Test
    void closeAfterGraceForceCloses() throws Exception {
        try (MossAssembly assembly = assembly("hang", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");

            CompletableFuture<TurnResult> turn = CompletableFuture.supplyAsync(
                    () -> server.submit(context, "hang"));
            awaitHealth(server, 1, 1);
            List<Long> dshPids = List.of(fakeDshPid(context));

            long started = System.nanoTime();
            server.close(Duration.ofMillis(100));
            long elapsed = System.nanoTime() - started;

            assertThat(elapsed).isLessThan(Duration.ofSeconds(2).toNanos());
            assertThat(turn.get(5, TimeUnit.SECONDS).status())
                    .isEqualTo(TurnResult.Status.FAILED);
            assertThat(server.health().closing()).isTrue();
            assertThat(server.health().runtimes()).isZero();
            awaitProcessesGone(dshPids);
        }
    }

    @Test
    void healthReflectsInFlightTurnsAndLogsTurnLifecycle() throws Exception {
        Logger registryLogger = (Logger) LoggerFactory.getLogger(SessionKernelRegistry.class);
        Level previous = registryLogger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        registryLogger.addAppender(appender);
        registryLogger.setLevel(Level.INFO);
        try (MossAssembly assembly = assembly("hang", Duration.ofMinutes(1), Duration.ofSeconds(2))) {
            MossServer server = assembly.server();
            TenancyContext context = server.enter("t_default", "cli", "alice", "Alice");

            CompletableFuture<TurnResult> turn = CompletableFuture.supplyAsync(
                    () -> server.submit(context, "hang"));
            awaitHealth(server, 1, 1);
            assertThat(server.health().storesOk()).isTrue();
            assertThat(server.health().inFlightTurns()).isEqualTo(1);

            server.stop(context);
            turn.get(5, TimeUnit.SECONDS);

            List<String> messages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage)
                    .toList();
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("turn submitted", context.session().sessionId(), "run=t_"));
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("turn finished", context.session().sessionId(), "STOPPED"));
            assertThat(messages).anySatisfy(message -> assertThat(message)
                    .contains("runtime stopped", context.session().sessionId()));
            assertThat(messages).allSatisfy(message -> assertThat(message)
                    .doesNotContain("XIAOMI_API_KEY")
                    .doesNotContain(tempDir.toString()));
        } finally {
            registryLogger.detachAppender(appender);
            registryLogger.setLevel(previous);
        }
    }

    private long fakeDshPid(TenancyContext context) throws IOException {
        Path workspace = lastStorage
                .resolve("tenants/t_default/principals/" + context.principal().principalId())
                .resolve("workspace");
        return Long.parseLong(Files.readString(workspace.resolve("fake-dsh.pid")).trim());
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
    void toolGuardStartsAndStopsWithServer() throws Exception {
        ToolGuardSettings guard =
                new ToolGuardSettings(true, false, Duration.ofMinutes(5), null);
        try (MossAssembly assembly =
                     assembly("happy", Duration.ofMinutes(1), Duration.ofSeconds(1), guard)) {
            MossServer server = assembly.server();
            assertThat(server.toolGuard()).isNotNull();

            server.start();
            String baseUrl = server.toolGuard().baseUrl();
            assertThat(baseUrl).startsWith("http://127.0.0.1:");
            HttpClient client = HttpClient.newHttpClient();
            assertThat(get(client, baseUrl + "/moss/tools/approvals/missing").statusCode())
                    .isEqualTo(401);

            server.close();
            assertThatThrownBy(() -> get(client, baseUrl + "/moss/tools/approvals/missing"))
                    .isInstanceOf(IOException.class);
        }
    }

    @Test
    void toolGuardDisabledHasNoServer() {
        try (MossAssembly assembly =
                     assembly("happy", Duration.ofMinutes(1), Duration.ofSeconds(1))) {
            assertThat(assembly.server().toolGuard()).isNull();
        }
    }

    private static HttpResponse<String> get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private MossAssembly assembly(String scenario, Duration idleTimeout, Duration shutdownGrace) {
        return assembly(scenario, idleTimeout, shutdownGrace, ToolGuardSettings.disabled());
    }

    private MossAssembly assembly(String scenario, Duration idleTimeout, Duration shutdownGrace,
                                  ToolGuardSettings toolGuard) {
        Path storage = tempDir.resolve("storage-" + sequence.incrementAndGet()).toAbsolutePath();
        lastStorage = storage;
        Path dshBase = tempDir.resolve("dsh-base").toAbsolutePath();
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        List<String> command = List.of(
                java.toString(),
                "-cp", System.getProperty("java.class.path"),
                FakeDshMain.class.getName(), scenario);
        DshSettings dsh = new DshSettings(
                "0.2.3-alpha.2", "moss-poc", "xiaomi", "mimo-v2.6-flash",
                dshBase, "XIAOMI_API_KEY",
                Duration.ofSeconds(5), Duration.ofSeconds(2), command);
        MossConfig config = new MossConfig(
                "t_default", "Default", "cli", null, null,
                storage, false, dsh, null,
                idleTimeout, Duration.ofSeconds(1), shutdownGrace, Duration.ofSeconds(1),
                toolGuard, Map.of());
        return MossAssembly.open(config);
    }

    private Path invocationLog() throws IOException {
        try (var paths = Files.walk(tempDir)) {
            return paths.filter(path -> path.getFileName().toString().equals("dsh-invocations.log"))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("fake DSH did not record invocations"));
        }
    }

    private Path patchFor(TenancyContext context) throws IOException {
        String principalId = context.principal().principalId();
        try (var paths = Files.walk(tempDir)) {
            return paths.filter(path -> path.getFileName().toString().equals("session-root.patch.yml"))
                    .filter(path -> path.toString().contains(principalId))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("missing patch for " + principalId));
        }
    }

    private static AgentDefinition definition(TenancyContext context, String persona) {
        return new AgentDefinition(
                context.tenant().tenantId(),
                context.principal().principalId(),
                context.agent().agentId(),
                new ModelSelection("xiaomi", "mimo-v2.6-flash", null),
                persona, "");
    }

    private void release(TenancyContext context) throws IOException {
        Path workspace = lastStorage
                .resolve("tenants/t_default/principals/" + context.principal().principalId())
                .resolve("workspace");
        Files.writeString(workspace.resolve("release-turn"), "go");
    }

    private static void awaitHealth(MossServer server, int runtimes, int turns)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            MossServer.Health health = server.health();
            if (health.runtimes() == runtimes && health.inFlightTurns() == turns) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("health did not reach runtimes=" + runtimes
                + " turns=" + turns + ": " + server.health());
    }

    private static int count(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }
}
