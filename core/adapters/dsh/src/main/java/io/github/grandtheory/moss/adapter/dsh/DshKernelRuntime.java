package io.github.grandtheory.moss.adapter.dsh;

import java.time.Duration;

import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.TurnObserver;

/** 把 {@link DshRuntime} 接到应用层的 Runtime seam 上。 */
public final class DshKernelRuntime implements KernelRuntime {

    private final DshRuntime runtime;

    public DshKernelRuntime(DshRuntime runtime) {
        this.runtime = runtime;
    }

    @Override
    public void begin(String runId, TurnObserver observer) {
        runtime.begin(runId, observer);
    }

    @Override
    public void reset() {
        runtime.reset();
    }

    @Override
    public void prompt(KernelPort.Prompt prompt) {
        runtime.prompt(prompt);
    }

    @Override
    public void compact(String sessionId) {
        runtime.compact(sessionId);
    }

    @Override
    public void shutdown(String sessionId) {
        runtime.shutdown();
    }

    @Override
    public void shutdown(String sessionId, Duration grace) {
        runtime.shutdown(grace);
    }

    @Override
    public void forceClose(String sessionId) {
        runtime.forceClose();
    }

    @Override
    public void stop(String sessionId) {
        runtime.stop();
    }

    @Override
    public boolean isAlive() {
        return runtime.isAlive();
    }

    @Override
    public boolean isBusy() {
        return runtime.isBusy();
    }
}
