package io.github.grandtheory.moss.application;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.KernelInvalidation;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;

/**
 * 会话级 Runtime 注册表：一个 Moss 会话一个 {@link KernelRuntime}。
 *
 * <p>只负责注册、复用、关闭；Runtime 怎么启动由 {@link KernelRuntimeFactory} 决定。
 * 启动失败按一轮失败上抛，不留下半轮。
 */
public final class SessionKernelRegistry implements KernelPort, KernelInvalidation {

    private static final Logger log = LoggerFactory.getLogger(SessionKernelRegistry.class);

    private final KernelRuntimeFactory factory;
    private final Map<String, KernelRuntime> runtimes = new ConcurrentHashMap<>();
    private final Map<String, Long> desiredGenerations = new ConcurrentHashMap<>();
    private final Map<String, Long> runtimeGenerations = new ConcurrentHashMap<>();
    /** 每个 session 的启动/占用串行化；一轮真正执行时不持有。 */
    private final Map<String, Object> admissionLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public SessionKernelRegistry(KernelRuntimeFactory factory) {
        this.factory = factory;
    }

    @Override
    public void prompt(Prompt prompt) {
        String sessionId = prompt.sessionId();
        KernelRuntime runtime;
        // 启动、generation 判定与 begin 串行化；一轮真正执行时不持有锁。
        synchronized (lockFor(sessionId)) {
            long desiredGeneration = desiredGenerations.getOrDefault(sessionId, 0L);
            // 只有新建/重启了 Runtime 才能把 generation 推进到 desired；
            // 在途时保留的旧 Runtime 可能随后腾出来，不能让它冒充新配置。
            boolean startedForDesired = false;
            KernelRuntime current = runtimes.get(sessionId);
            if (current != null) {
                Long startedGeneration = runtimeGenerations.get(sessionId);
                boolean stale = !current.isAlive()
                        || startedGeneration == null
                        || startedGeneration != desiredGeneration;
                if (stale) {
                    if (current.isAlive() && current.isBusy()) {
                        // 在途轮次还在跑：为换模型关闭它会打断当前回答。
                        // 保留 Runtime；即使这一轮随后结束并让 begin 成功，
                        // 也不能把 desired 写进 generation，下一次 prompt 再重启。
                    } else {
                        // 崩溃或模型变更：下一轮必须换新 Runtime，不能复用旧进程。
                        closeRuntime(sessionId, current);
                        runtimeGenerations.remove(sessionId);
                        startedForDesired = true;
                    }
                } else {
                    startedForDesired = true;
                }
            } else {
                startedForDesired = true;
            }
            try {
                runtime = runtimes.computeIfAbsent(sessionId, id -> {
                    if (closed.get()) {
                        throw new IllegalStateException("Runtime registry is closed");
                    }
                    return factory.start(id);
                });
            } catch (RuntimeException failure) {
                if (closed.get()) {
                    throw new KernelSubmissionException("Runtime registry is closed", failure);
                }
                throw new KernelSubmissionException("启动 Runtime 失败", failure);
            }
            if (closed.get()) {
                closeRuntime(sessionId, runtime);
                throw new KernelSubmissionException("Runtime registry is closed",
                        new IllegalStateException("closed"));
            }
            try {
                runtime.begin(prompt.runId(), prompt.observer());
            } catch (RuntimeException failure) {
                if (failure instanceof IllegalStateException) {
                    // begin 因并发占用失败：在途轮次还在跑，不能关闭它的 runtime。
                    throw failure;
                }
                // begin 的真实故障：这个 runtime 已不可用，摘掉并关闭，下一轮重新启动。
                closeRuntime(sessionId, runtime);
                throw new KernelSubmissionException("占用 Runtime 失败", failure);
            }
            // 只有真正占用成功且 Runtime 已对应 desired 才登记；
            // busy 失败或“保留旧 Runtime”都不能覆盖在途轮次的记录。
            if (startedForDesired) {
                runtimeGenerations.put(sessionId, desiredGeneration);
            }
        }
        try {
            runtime.prompt(prompt);
        } catch (RuntimeException failure) {
            // 半轮状态不能留给下一条消息；死掉的 runtime 也不要继续复用。
            try {
                runtime.reset();
            } catch (RuntimeException resetFailure) {
                if (resetFailure != failure) {
                    failure.addSuppressed(resetFailure);
                }
            } finally {
                closeRuntime(sessionId, runtime);
            }
            throw new KernelSubmissionException("提交 turn 失败", failure);
        }
    }

    private Object lockFor(String sessionId) {
        return admissionLocks.computeIfAbsent(sessionId, id -> new Object());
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
        runtimeGenerations.remove(sessionId);
        desiredGenerations.remove(sessionId);
        // admission lock 不在这里移除：持锁的 prompt 还在启动时换掉锁对象，
        // 会让新 prompt 与它并行进入同一 session；只在 close() 统一清理。
        if (runtime != null) {
            shutdownRuntime(sessionId, runtime);
        }
    }

    @Override
    public void invalidate(String sessionId) {
        desiredGenerations.merge(sessionId, 1L, Long::sum);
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
                break;
            }
            // 按实例条件删除：close 与在途 start 交错时，不能误删刚换上的新 runtime。
            if (runtimes.remove(entry.getKey(), entry.getValue())) {
                shutdownRuntime(entry.getKey(), entry.getValue());
            }
        }
        runtimeGenerations.clear();
        desiredGenerations.clear();
        admissionLocks.clear();
    }
}
