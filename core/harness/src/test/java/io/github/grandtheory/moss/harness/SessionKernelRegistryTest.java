package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.lang.reflect.Field;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.KernelSubmissionException;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.Usage;
import io.github.grandtheory.moss.application.toolguard.ActiveTurn;
import io.github.grandtheory.moss.application.toolguard.TurnLedger;
import io.github.grandtheory.moss.harness.memory.InMemoryTurnLedger;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntime;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntimeFactory;
import io.github.grandtheory.moss.harness.support.FixedClock;

/** 注册表的失败语义：半轮必须清掉，死掉的 Runtime 不能复用。 */
class SessionKernelRegistryTest {

    @Test
    void failingPromptResetsAndShutsDownRuntime() {
        List<FailingRuntime> created = new ArrayList<>();
        KernelRuntimeFactory factory = sessionId -> {
            FailingRuntime runtime = new FailingRuntime(sessionId);
            created.add(runtime);
            return runtime;
        };
        SessionKernelRegistry registry = new SessionKernelRegistry(factory);

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(KernelSubmissionException.class);

        assertThat(created).hasSize(1);
        assertThat(created.get(0).resets).isEqualTo(1);
        assertThat(created.get(0).shutDown).isTrue();

        // 失败的 Runtime 已被摘除，下一轮重新启动。
        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(KernelSubmissionException.class);
        assertThat(created).hasSize(2);
    }

    @Test
    void beginFailureKeepsInFlightRuntimeOpen() {
        BusyRuntime runtime = new BusyRuntime();
        SessionKernelRegistry registry =
                new SessionKernelRegistry(sessionId -> runtime);

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(runtime.resets).isZero();
        assertThat(runtime.shutDown).isFalse();
    }

    @Test
    void fatalBeginFailureClosesRuntimeAndAllowsRestart() {
        List<BrokenBeginRuntime> created = new ArrayList<>();
        KernelRuntimeFactory factory = sessionId -> {
            BrokenBeginRuntime runtime = new BrokenBeginRuntime();
            created.add(runtime);
            return runtime;
        };
        SessionKernelRegistry registry = new SessionKernelRegistry(factory);

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(KernelSubmissionException.class);
        assertThat(created.get(0).shutDown).isTrue();

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(KernelSubmissionException.class);
        assertThat(created).hasSize(2);
    }

    @Test
    void busyKeptRuntimeNeverAdvancesGeneration() {
        List<RaceRuntime> created = new ArrayList<>();
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> {
            RaceRuntime runtime = new RaceRuntime();
            created.add(runtime);
            return runtime;
        });
        registry.prompt(prompt("s_race"));
        registry.invalidate("s_race");

        // 在途时保留旧 Runtime；这一轮随后结束并让 begin 成功，也不能记成新 generation。
        RaceRuntime first = created.get(0);
        first.busy = true;
        registry.prompt(prompt("s_race"));
        assertThat(created).hasSize(1);

        // 下一次 prompt 看到 generation 未推进，必须重启。
        registry.prompt(prompt("s_race"));
        assertThat(created).hasSize(2);
        assertThat(first.shutDown).isTrue();
        registry.close();
    }

    @Test
    void fatalBeginFailureLeavesNoGenerationResidue() throws Exception {
        AtomicInteger starts = new AtomicInteger();
        KernelRuntimeFactory factory = sessionId -> starts.incrementAndGet() == 1
                ? new BrokenBeginRuntime()
                : new FakeKernelRuntime(sessionId);
        SessionKernelRegistry registry = new SessionKernelRegistry(factory);

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(KernelSubmissionException.class);
        assertThat(generations(registry, "runtimeGenerations")).doesNotContainKey("s_1");
        assertThat(generations(registry, "desiredGenerations")).doesNotContainKey("s_1");
        registry.prompt(prompt("s_1"));

        assertThat(starts).hasValue(2);
        assertThat(registry.activeRuntimes()).isEqualTo(1);
        registry.close();
    }

    @Test
    void reapIdleClosesIdleRuntimeAndLeavesNoGenerationResidue() {
        FixedClock clock = new FixedClock(Instant.parse("2026-11-30T00:00:00Z"));
        FakeKernelRuntimeFactory factory = new FakeKernelRuntimeFactory();
        SessionKernelRegistry registry = new SessionKernelRegistry(factory, clock);
        registry.prompt(prompt("s_1"));

        clock.advance(Duration.ofMinutes(2));
        int reaped = registry.reapIdle(clock.now().minus(Duration.ofMinutes(1)));

        assertThat(reaped).isEqualTo(1);
        assertThat(factory.lastStarted().shutDown()).isTrue();
        assertThat(registry.activeRuntimes()).isZero();

        registry.prompt(prompt("s_1"));
        assertThat(factory.started()).hasSize(2);
        registry.close();
    }

    @Test
    void reapIdleDoesNotCloseBusyRuntime() throws Exception {
        FixedClock clock = new FixedClock(Instant.parse("2026-11-30T00:00:00Z"));
        AtomicReference<BlockingRuntime> created = new AtomicReference<>();
        CountDownLatch createdLatch = new CountDownLatch(1);
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> {
            BlockingRuntime runtime = new BlockingRuntime();
            created.set(runtime);
            createdLatch.countDown();
            return runtime;
        }, clock);

        CompletableFuture<Void> submitted = CompletableFuture.runAsync(
                () -> registry.prompt(prompt("s_1")));
        assertThat(createdLatch.await(2, TimeUnit.SECONDS)).isTrue();
        BlockingRuntime runtime = created.get();
        assertThat(runtime.awaitBusy()).isTrue();

        clock.advance(Duration.ofMinutes(2));
        assertThat(registry.reapIdle(clock.now().minus(Duration.ofMinutes(1)))).isZero();
        assertThat(runtime.shutDown).isFalse();

        runtime.release();
        submitted.get(5, TimeUnit.SECONDS);
        registry.close();
    }

    @Test
    @SuppressWarnings("unchecked")
    void reapIdleKeepsDesiredGenerationAndDropsRuntimeGeneration() throws Exception {
        FixedClock clock = new FixedClock(Instant.parse("2026-11-30T00:00:00Z"));
        FakeKernelRuntimeFactory factory = new FakeKernelRuntimeFactory();
        SessionKernelRegistry registry = new SessionKernelRegistry(factory, clock);
        try {
            registry.prompt(prompt("s_1"));
            registry.invalidate("s_1");
            clock.advance(Duration.ofMinutes(2));

            assertThat(registry.reapIdle(clock.now().minus(Duration.ofMinutes(1)))).isEqualTo(1);
            assertThat(generations(registry, "desiredGenerations"))
                    .containsEntry("s_1", 1L);
            assertThat(generations(registry, "runtimeGenerations"))
                    .doesNotContainKey("s_1");

            registry.prompt(prompt("s_1"));
            assertThat(generations(registry, "runtimeGenerations"))
                    .containsEntry("s_1", 1L);
        } finally {
            registry.close();
        }
    }

    @Test
    void closeHonorsGlobalDeadlineAndForceClosesRemainingRuntimes() {
        List<DeadlineRuntime> created = new ArrayList<>();
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> {
            DeadlineRuntime runtime = new DeadlineRuntime();
            created.add(runtime);
            return runtime;
        });
        try {
            registry.prompt(prompt("s_1"));
            registry.prompt(prompt("s_2"));

            long start = System.nanoTime();
            registry.close(Duration.ofMillis(100));
            long elapsed = System.nanoTime() - start;

            assertThat(elapsed).isLessThan(Duration.ofSeconds(1).toNanos());
            assertThat(created).anySatisfy(runtime -> assertThat(runtime.forceClosed).isTrue());
        } finally {
            registry.close();
        }
    }

    @Test
    void stopSettlesInFlightTurnAsStopped() throws Exception {
        AtomicReference<BlockingRuntime> created = new AtomicReference<>();
        CountDownLatch createdLatch = new CountDownLatch(1);
        SessionKernelRegistry registry = new SessionKernelRegistry(sessionId -> {
            BlockingRuntime runtime = new BlockingRuntime();
            created.set(runtime);
            createdLatch.countDown();
            return runtime;
        });

        CompletableFuture<TurnResult> finished = new CompletableFuture<>();
        CompletableFuture<Void> submitted = CompletableFuture.runAsync(
                () -> registry.prompt(prompt("s_1", finished)));
        assertThat(createdLatch.await(2, TimeUnit.SECONDS)).isTrue();
        BlockingRuntime runtime = created.get();
        assertThat(runtime.awaitBusy()).isTrue();

        registry.stop("s_1");

        assertThat(finished.get(5, TimeUnit.SECONDS).status())
                .isEqualTo(TurnResult.Status.STOPPED);
        assertThat(runtime.stopped).isTrue();
        assertThat(runtime.shutDown).isTrue();
        assertThat(registry.activeRuntimes()).isZero();
        submitted.get(5, TimeUnit.SECONDS);
        registry.close();
    }

    @Test
    void closeShutsDownEveryRuntimeAndRejectsNewPrompts() {
        FakeKernelRuntimeFactory factory = new FakeKernelRuntimeFactory();
        SessionKernelRegistry registry = new SessionKernelRegistry(factory);
        registry.prompt(prompt("s_1"));
        registry.prompt(prompt("s_2"));

        registry.close();

        assertThat(factory.started()).hasSize(2);
        assertThat(factory.started()).allSatisfy(runtime -> assertThat(runtime.shutDown()).isTrue());
        assertThatThrownBy(() -> registry.prompt(prompt("s_3")))
                .isInstanceOf(KernelSubmissionException.class);
    }

    @Test
    void turnLedgerBindsPromptAndClearsOnFinish() {
        InMemoryTurnLedger ledger = new InMemoryTurnLedger();
        AtomicReference<ActiveTurn> duringPrompt = new AtomicReference<>();
        SessionKernelRegistry registry = new SessionKernelRegistry(
                sessionId -> new ProbeRuntime(ledger, sessionId, duringPrompt),
                Clock.system(), ledger);

        registry.prompt(prompt("s_1"));

        assertThat(duringPrompt.get()).isNotNull();
        assertThat(duringPrompt.get().turnId()).isEqualTo("t_1");
        assertThat(ledger.current("s_1")).isEmpty();
        registry.close();
    }

    @Test
    void turnLedgerStaysActiveUntilCoreReportsTurnEnd() {
        InMemoryTurnLedger ledger = new InMemoryTurnLedger();
        AtomicReference<TurnObserver> observer = new AtomicReference<>();
        SessionKernelRegistry registry = new SessionKernelRegistry(
                sessionId -> new DeferredRuntime(observer), Clock.system(), ledger);

        registry.prompt(prompt("s_1"));

        // DSH 的 session/prompt 只返回受理回执；turn 还没结束时 ledger 必须保持占用，
        // 否则模型随后的工具调用会被判成没有在途 turn。
        assertThat(ledger.current("s_1")).isPresent();
        assertThat(ledger.current("s_1").orElseThrow().turnId()).isEqualTo("t_1");

        observer.get().onFinished(new TurnResult(
                TurnResult.Status.FINISHED, "done", null, Usage.EMPTY));
        assertThat(ledger.current("s_1")).isEmpty();
        registry.close();
    }

    @Test
    void ledgerConflictResetsNewBeginWithoutClosingRuntime() {
        FakeKernelRuntime runtime = new FakeKernelRuntime("s_1");
        TurnLedger conflicting = new TurnLedger() {
            @Override
            public ActiveTurn begin(String sessionId, String turnId) {
                throw new IllegalStateException("Session 已有在途 turn");
            }

            @Override
            public void end(String sessionId, String turnId) {
            }

            @Override
            public Optional<ActiveTurn> current(String sessionId) {
                return Optional.empty();
            }
        };
        SessionKernelRegistry registry = new SessionKernelRegistry(
                sessionId -> runtime, Clock.system(), conflicting);

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(IllegalStateException.class);

        assertThat(runtime.resets()).isEqualTo(1);
        assertThat(runtime.shutDown()).isFalse();
        registry.close();
    }

    @Test
    void turnLedgerStaysEmptyWhenBeginFails() {
        InMemoryTurnLedger ledger = new InMemoryTurnLedger();
        SessionKernelRegistry registry = new SessionKernelRegistry(
                sessionId -> new BrokenBeginRuntime(), Clock.system(), ledger);

        assertThatThrownBy(() -> registry.prompt(prompt("s_1")))
                .isInstanceOf(KernelSubmissionException.class);

        assertThat(ledger.current("s_1")).isEmpty();
        registry.close();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Long> generations(
            SessionKernelRegistry registry, String field) throws Exception {
        Field declared = SessionKernelRegistry.class.getDeclaredField(field);
        declared.setAccessible(true);
        return (Map<String, Long>) declared.get(registry);
    }

    private static KernelPort.Prompt prompt(String sessionId) {
        return new KernelPort.Prompt("t_1", sessionId, "main@p_1", "hello", result -> {
        });
    }

    private static KernelPort.Prompt prompt(
            String sessionId, CompletableFuture<TurnResult> finished) {
        return new KernelPort.Prompt("t_1", sessionId, "main@p_1", "hello", finished::complete);
    }

    /** 关闭时按传入 grace 睡眠；用于验证全局截止时间会强杀剩余 Runtime。 */
    private static final class DeadlineRuntime implements KernelRuntime {

        private boolean forceClosed;

        @Override
        public void begin(String runId, TurnObserver observer) {
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            prompt.observer().onFinished(new TurnResult(
                    TurnResult.Status.FINISHED, "done", null, Usage.EMPTY));
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId, Duration grace) {
            try {
                // 故意超过给它的预算，保证下一次循环拿到的 remaining <= 0，走强杀路径。
                Thread.sleep(grace.toMillis() + 50);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        @Override
        public void forceClose(String sessionId) {
            forceClosed = true;
        }

        @Override
        public void reset() {
        }
    }

    /** begin 后阻塞在 prompt 里；用于验证 busy / stop / reap 的并发语义。 */
    private static final class BlockingRuntime implements KernelRuntime {

        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch busy = new CountDownLatch(1);
        private final AtomicBoolean inFlight = new AtomicBoolean();
        private volatile TurnObserver observer;
        private volatile boolean shutDown;
        private volatile boolean stopped;

        boolean awaitBusy() throws InterruptedException {
            return busy.await(2, TimeUnit.SECONDS);
        }

        void release() {
            release.countDown();
        }

        @Override
        public void begin(String runId, TurnObserver observer) {
            if (!inFlight.compareAndSet(false, true)) {
                throw new IllegalStateException("已有在途轮次");
            }
            this.observer = observer;
            busy.countDown();
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            try {
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
            TurnObserver current = observer;
            observer = null;
            inFlight.set(false);
            if (current != null) {
                current.onFinished(new TurnResult(
                        TurnResult.Status.FINISHED, "done", null, Usage.EMPTY));
            }
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
            TurnObserver current = observer;
            observer = null;
            inFlight.set(false);
            shutDown = true;
            release.countDown();
            if (current != null) {
                current.onFinished(TurnResult.failed("shutdown"));
            }
        }

        @Override
        public boolean stop(String sessionId) {
            TurnObserver current = observer;
            observer = null;
            inFlight.set(false);
            stopped = true;
            shutDown = true;
            release.countDown();
            if (current != null) {
                current.onFinished(new TurnResult(
                        TurnResult.Status.STOPPED, "", "stopped", Usage.EMPTY));
            }
            return true;
        }

        @Override
        public void reset() {
            inFlight.set(false);
        }

        @Override
        public boolean isBusy() {
            return inFlight.get();
        }
    }

    private static final class FailingRuntime implements KernelRuntime {

        private final String sessionId;
        private int resets;
        private boolean shutDown;

        private FailingRuntime(String sessionId) {
            this.sessionId = sessionId;
        }

        @Override
        public void begin(String runId, TurnObserver observer) {
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            throw new IllegalStateException("boom: " + sessionId);
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
            shutDown = true;
        }

        @Override
        public void reset() {
            resets++;
        }
    }

    private static final class BrokenBeginRuntime implements KernelRuntime {

        private boolean shutDown;

        @Override
        public void begin(String runId, TurnObserver observer) {
            throw new RuntimeException("begin 故障");
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            throw new AssertionError("begin 故障后不应提交");
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
            shutDown = true;
        }

        @Override
        public void reset() {
        }
    }

    /** isBusy 先为 true、随后 begin 仍能成功：模拟在途轮次刚好结束的窗口。 */
    private static final class RaceRuntime implements KernelRuntime {

        private boolean busy;
        private boolean shutDown;

        @Override
        public void begin(String runId, TurnObserver observer) {
            busy = true;
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            busy = false;
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
            shutDown = true;
        }

        @Override
        public void reset() {
        }

        @Override
        public boolean isBusy() {
            return busy;
        }
    }

    /** prompt 只受理、不自动收口；用于模拟 DSH 的异步 turn。 */
    private static final class DeferredRuntime implements KernelRuntime {

        private final AtomicReference<TurnObserver> observer;

        private DeferredRuntime(AtomicReference<TurnObserver> observer) {
            this.observer = observer;
        }

        @Override
        public void begin(String runId, TurnObserver observer) {
            this.observer.set(observer);
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            // 受理回执立即返回；终态由测试显式触发。
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
        }

        @Override
        public void reset() {
        }
    }

    /** 在 prompt 被调用时读取 turn ledger，用于验证登记/清理时机。 */
    private static final class ProbeRuntime implements KernelRuntime {

        private final InMemoryTurnLedger ledger;
        private final String sessionId;
        private final AtomicReference<ActiveTurn> duringPrompt;

        private ProbeRuntime(InMemoryTurnLedger ledger, String sessionId,
                             AtomicReference<ActiveTurn> duringPrompt) {
            this.ledger = ledger;
            this.sessionId = sessionId;
            this.duringPrompt = duringPrompt;
        }

        @Override
        public void begin(String runId, TurnObserver observer) {
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            duringPrompt.set(ledger.current(sessionId).orElse(null));
            prompt.observer().onFinished(new TurnResult(
                    TurnResult.Status.FINISHED, "done", null, Usage.EMPTY));
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
        }

        @Override
        public void reset() {
        }
    }

    private static final class BusyRuntime implements KernelRuntime {

        private int resets;
        private boolean shutDown;

        @Override
        public void begin(String runId, TurnObserver observer) {
            throw new IllegalStateException("已有在途轮次");
        }

        @Override
        public void prompt(KernelPort.Prompt prompt) {
            throw new AssertionError("begin 失败后不应提交");
        }

        @Override
        public void compact(String sessionId) {
        }

        @Override
        public void shutdown(String sessionId) {
            shutDown = true;
        }

        @Override
        public void reset() {
            resets++;
        }
    }
}
