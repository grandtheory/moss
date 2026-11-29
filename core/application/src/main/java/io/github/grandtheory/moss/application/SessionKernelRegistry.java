package io.github.grandtheory.moss.application;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;

/**
 * 会话级 Runtime 注册表：一个 Moss 会话一个 {@link KernelRuntime}。
 *
 * <p>只负责注册、复用、关闭；Runtime 怎么启动由 {@link KernelRuntimeFactory} 决定。
 * 启动失败按一轮失败上抛，不留下半轮。
 */
public final class SessionKernelRegistry implements KernelPort {

    private static final Logger log = LoggerFactory.getLogger(SessionKernelRegistry.class);

    private final KernelRuntimeFactory factory;
    private final Map<String, KernelRuntime> runtimes = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public SessionKernelRegistry(KernelRuntimeFactory factory) {
        this.factory = factory;
    }

    @Override
    public void prompt(Prompt prompt) {
        KernelRuntime stale = runtimes.get(prompt.sessionId());
        if (stale != null && !stale.isAlive()) {
            // 崩溃后留下死 Runtime：先摘除，让下面重新启动，而不是让这一轮白失败。
            closeRuntime(prompt.sessionId(), stale);
        }
        KernelRuntime runtime;
        try {
            runtime = runtimes.computeIfAbsent(prompt.sessionId(), sessionId -> {
                if (closed.get()) {
                    throw new IllegalStateException("Runtime registry is closed");
                }
                return factory.start(sessionId);
            });
        } catch (RuntimeException failure) {
            if (closed.get()) {
                throw new KernelSubmissionException("Runtime registry is closed", failure);
            }
            throw new KernelSubmissionException("启动 Runtime 失败", failure);
        }
        if (closed.get()) {
            closeRuntime(prompt.sessionId(), runtime);
            throw new KernelSubmissionException("Runtime registry is closed",
                    new IllegalStateException("closed"));
        }
        boolean begun = false;
        try {
            runtime.begin(prompt.runId(), prompt.observer());
            begun = true;
            runtime.prompt(prompt);
        } catch (RuntimeException failure) {
            if (begun) {
                // 半轮状态不能留给下一条消息；死掉的 runtime 也不要继续复用。
                try {
                    runtime.reset();
                } catch (RuntimeException resetFailure) {
                    if (resetFailure != failure) {
                        failure.addSuppressed(resetFailure);
                    }
                } finally {
                    closeRuntime(prompt.sessionId(), runtime);
                }
                throw new KernelSubmissionException("提交 turn 失败", failure);
            }
            if (failure instanceof IllegalStateException) {
                // begin 因并发占用失败：在途轮次还在跑，不能关闭它的 runtime。
                throw failure;
            }
            // begin 的真实故障：这个 runtime 已不可用，摘掉并关闭，下一轮重新启动。
            closeRuntime(prompt.sessionId(), runtime);
            throw new KernelSubmissionException("占用 Runtime 失败", failure);
        }
    }

    @Override
    public void compact(String sessionId) {
        if (closed.get()) {
            return;
        }
        KernelRuntime runtime = runtimes.get(sessionId);
        if (runtime == null) {
            log.debug("compact for {} has no runtime; skipped", sessionId);
            return;
        }
        runtime.compact(sessionId);
    }

    @Override
    public void shutdown(String sessionId) {
        KernelRuntime runtime = runtimes.remove(sessionId);
        if (runtime != null) {
            shutdownRuntime(sessionId, runtime);
        }
    }

    /** 只关闭仍是这个实例的 runtime，避免误关同 key 上被重新创建的实例。 */
    private void closeRuntime(String sessionId, KernelRuntime expected) {
        if (runtimes.remove(sessionId, expected)) {
            shutdownRuntime(sessionId, expected);
        }
    }

    private void shutdownRuntime(String sessionId, KernelRuntime runtime) {
        try {
            runtime.shutdown(sessionId);
        } catch (RuntimeException failure) {
            log.warn("shutdown {} failed: {}", sessionId, failure.getMessage());
        }
    }

    /** 关闭注册表；之后不能再启动新 Runtime。 */
    public void close() {
        closed.set(true);
        while (true) {
            Map.Entry<String, KernelRuntime> entry =
                    runtimes.entrySet().stream().findAny().orElse(null);
            if (entry == null) {
                return;
            }
            // 按实例条件删除：close 与在途 start 交错时，不能误删刚换上的新 runtime。
            if (runtimes.remove(entry.getKey(), entry.getValue())) {
                shutdownRuntime(entry.getKey(), entry.getValue());
            }
        }
    }
}
