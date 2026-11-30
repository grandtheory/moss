package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.KernelSubmissionException;
import io.github.grandtheory.moss.application.SessionKernelRegistry;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.harness.support.FakeKernelRuntimeFactory;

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

    private static KernelPort.Prompt prompt(String sessionId) {
        return new KernelPort.Prompt("t_1", sessionId, "main@p_1", "hello", result -> {
        });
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
