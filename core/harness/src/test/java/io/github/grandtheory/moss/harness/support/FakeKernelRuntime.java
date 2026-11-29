package io.github.grandtheory.moss.harness.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.port.Usage;

/** 不启动进程的 Runtime：收到 prompt 立即回 echo 终态，并记录生命周期调用。 */
public final class FakeKernelRuntime implements KernelRuntime {

    private final String sessionId;
    private final List<KernelPort.Prompt> prompts = new CopyOnWriteArrayList<>();
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicBoolean shutDown = new AtomicBoolean();

    private volatile int resets;
    private volatile int compactions;

    public FakeKernelRuntime(String sessionId) {
        this.sessionId = sessionId;
    }

    @Override
    public void begin(String runId, TurnObserver observer) {
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("runtime 已有在途轮次: " + sessionId);
        }
    }

    @Override
    public void prompt(KernelPort.Prompt prompt) {
        prompts.add(prompt);
        busy.set(false);
        prompt.observer().onFinished(
                new TurnResult(TurnResult.Status.FINISHED, "echo:" + prompt.text(), null, Usage.EMPTY));
    }

    @Override
    public void compact(String sessionId) {
        compactions++;
    }

    @Override
    public void shutdown(String sessionId) {
        shutDown.set(true);
    }

    @Override
    public void reset() {
        resets++;
        busy.set(false);
    }

    public String sessionId() {
        return sessionId;
    }

    public List<KernelPort.Prompt> prompts() {
        return List.copyOf(prompts);
    }

    public int resets() {
        return resets;
    }

    public int compactions() {
        return compactions;
    }

    public boolean shutDown() {
        return shutDown.get();
    }
}
