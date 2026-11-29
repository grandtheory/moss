package io.github.grandtheory.moss.harness.support;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;

/** 每次 start 都新建一个 {@link FakeKernelRuntime}，并保留启动记录。 */
public final class FakeKernelRuntimeFactory implements KernelRuntimeFactory {

    private final List<FakeKernelRuntime> started = new CopyOnWriteArrayList<>();

    @Override
    public KernelRuntime start(String sessionId) {
        FakeKernelRuntime runtime = new FakeKernelRuntime(sessionId);
        started.add(runtime);
        return runtime;
    }

    public List<FakeKernelRuntime> started() {
        return List.copyOf(started);
    }

    public FakeKernelRuntime lastStarted() {
        if (started.isEmpty()) {
            throw new IllegalStateException("还没有启动过 Runtime");
        }
        return started.get(started.size() - 1);
    }
}
