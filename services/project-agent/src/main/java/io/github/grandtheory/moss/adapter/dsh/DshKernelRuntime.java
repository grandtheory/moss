package io.github.grandtheory.moss.adapter.dsh;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.TurnObserver;

/** 把 {@link DshRuntime} 接到应用层的 Runtime seam 上。 */
public final class DshKernelRuntime implements KernelRuntime {

    private final DshRuntime runtime;
    private final Runnable onClose;
    private final AtomicBoolean closedHook = new AtomicBoolean();

    public DshKernelRuntime(DshRuntime runtime) {
        this(runtime, () -> {
        });
    }

    public DshKernelRuntime(DshRuntime runtime, Runnable onClose) {
        this.runtime = runtime;
        this.onClose = onClose == null ? () -> {
        } : onClose;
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
        try {
            runtime.shutdown();
        } finally {
            revokeOnce();
        }
    }

    @Override
    public void shutdown(String sessionId, Duration grace) {
        try {
            runtime.shutdown(grace);
        } finally {
            revokeOnce();
        }
    }

    @Override
    public void forceClose(String sessionId) {
        try {
            runtime.forceClose();
        } finally {
            revokeOnce();
        }
    }

    @Override
    public boolean stop(String sessionId) {
        try {
            runtime.stop();
            return true;
        } finally {
            revokeOnce();
        }
    }

    private void revokeOnce() {
        if (closedHook.compareAndSet(false, true)) {
            onClose.run();
        }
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
