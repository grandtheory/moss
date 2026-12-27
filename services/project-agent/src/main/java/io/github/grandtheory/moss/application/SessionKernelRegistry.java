package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.KernelInvalidation;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.KernelRuntime;
import io.github.grandtheory.moss.application.port.KernelRuntimeFactory;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.application.toolguard.TurnLedger;

/**
 * 会话级 Runtime 注册表：一个 Moss 会话一个 {@link KernelRuntime}。
 *
 * <p>只负责注册、复用、关闭；Runtime 怎么启动由 {@link KernelRuntimeFactory} 决定。
 * 启动失败按一轮失败上抛，不留下半轮。
 */
public final class SessionKernelRegistry implements KernelPort, KernelInvalidation {

    private static final Logger log = LoggerFactory.getLogger(SessionKernelRegistry.class);

    private final KernelRuntimeFactory factory;
    private final Clock clock;
    private final TurnLedger turns;
    private final Map<String, KernelRuntime> runtimes = new ConcurrentHashMap<>();
    private final Map<String, Long> desiredGenerations = new ConcurrentHashMap<>();
    private final Map<String, Long> runtimeGenerations = new ConcurrentHashMap<>();
    private final Map<String, Instant> lastUsed = new ConcurrentHashMap<>();
    /** 每个 session 的启动/占用串行化；一轮真正执行时不持有。 */
    private final Map<String, Object> admissionLocks = new ConcurrentHashMap<>();
    private final AtomicBoolean closed = new AtomicBoolean();

    public SessionKernelRegistry(KernelRuntimeFactory factory) {
        this(factory, Clock.system());
    }

    public SessionKernelRegistry(KernelRuntimeFactory factory, Clock clock) {
        this(factory, clock, TurnLedger.NOOP);
    }

    public SessionKernelRegistry(KernelRuntimeFactory factory, Clock clock, TurnLedger turns) {
        this.factory = factory;
        this.clock = clock;
        this.turns = turns == null ? TurnLedger.NOOP : turns;
    }

    @Override
    public void prompt(Prompt prompt) {
        String sessionId = prompt.sessionId();
        AtomicBoolean stopped = new AtomicBoolean();
        TurnObserver delegate = prompt.observer();
        TurnObserver tracked = new TurnObserver() {
            @Override
            public void onFinished(TurnResult result) {
                // 终态一到就摘掉在途 turn。DSH 的 session/prompt 只返回受理回执，
                // 真正的 turn/end 在其后异步到达，所以不能按 prompt 返回时机清理。
                endTurn(sessionId, prompt.runId());
                // stop/shutdown 先摘 runtime、再收口；迟到的终态不能把 lastUsed 写回来。
                if (runtimes.containsKey(sessionId)) {
                    lastUsed.put(sessionId, clock.now());
                }
                if (result.status() == TurnResult.Status.STOPPED) {
                    stopped.set(true);
                }
                log.info("turn finished session={} run={} status={}",
                        sessionId, prompt.runId(), result.status());
                delegate.onFinished(result);
            }

            @Override
            public void onEvent(TurnEvent event) {
                delegate.onEvent(event);
            }
        };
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
            boolean[] created = {false};
            try {
                runtime = runtimes.computeIfAbsent(sessionId, id -> {
                    if (closed.get()) {
                        throw new IllegalStateException("Runtime registry is closed");
                    }
                    created[0] = true;
                    return factory.start(id);
                });
            } catch (RuntimeException failure) {
                if (closed.get()) {
                    throw new KernelSubmissionException("Runtime registry is closed", failure);
                }
                throw new KernelSubmissionException("启动 Runtime 失败", failure);
            }
            if (closed.get()) {
                // close() 可能已经扫过 map；只强杀本次刚启动的进程，避免误伤复用的在途 Runtime。
                if (created[0] && runtimes.remove(sessionId, runtime)) {
                    runtimeGenerations.remove(sessionId);
                    lastUsed.remove(sessionId);
                    forceCloseRuntime(sessionId, runtime);
                }
                throw new KernelSubmissionException("Runtime registry is closed",
                        new IllegalStateException("closed"));
            }
            try {
                runtime.begin(prompt.runId(), tracked);
            } catch (RuntimeException failure) {
                if (failure instanceof IllegalStateException) {
                    // begin 因并发占用失败：在途轮次还在跑，不能关闭它的 runtime。
                    throw failure;
                }
                // begin 的真实故障：这个 runtime 已不可用，摘掉并关闭，下一轮重新启动。
                closeRuntime(sessionId, runtime);
                throw new KernelSubmissionException("占用 Runtime 失败", failure);
            }
            try {
                turns.begin(sessionId, prompt.runId());
            } catch (RuntimeException failure) {
                // ledger 还认为上一轮在途：按 busy 处理，腾出 runtime 但不要关闭共享进程；
                // 不能像真实故障那样关掉正在跑上一轮的 Runtime。
                try {
                    runtime.reset();
                } catch (RuntimeException resetFailure) {
                    failure.addSuppressed(resetFailure);
                }
                if (failure instanceof IllegalStateException) {
                    throw failure;
                }
                closeRuntime(sessionId, runtime);
                throw new KernelSubmissionException("登记 turn 失败", failure);
            }
            lastUsed.put(sessionId, clock.now());
            log.info("turn submitted session={} run={}", sessionId, prompt.runId());
            // 只有真正占用成功且 Runtime 已对应 desired 才登记；
            // busy 失败或“保留旧 Runtime”都不能覆盖在途轮次的记录。
            if (startedForDesired) {
                runtimeGenerations.put(sessionId, desiredGeneration);
            }
        }
        KernelPort.Prompt trackedPrompt = new KernelPort.Prompt(
                prompt.runId(), prompt.sessionId(), prompt.agentId(), prompt.text(), tracked);
        try {
            runtime.prompt(trackedPrompt);
        } catch (RuntimeException failure) {
            // 提交失败时不会有 turn/end 回调；这里必须自己摘掉刚登记的 turn。
            endTurn(sessionId, prompt.runId());
            // stop 可能在 begin 之后、提交之前收口；此时结果已经交给调用方，
            // 不能再用提交错误覆盖 STOPPED。崩溃/失败仍按原有语义上抛。
            if (stopped.get()) {
                return;
            }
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

    /** ledger 失败不能反过来吞掉/覆盖 turn 的终态。 */
    private void endTurn(String sessionId, String turnId) {
        try {
            turns.end(sessionId, turnId);
        } catch (RuntimeException failure) {
            log.warn("turn ledger end failed session={} run={}: {}",
                    sessionId, turnId, failure.getMessage());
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
        lastUsed.remove(sessionId);
        // admission lock 不在这里移除：持锁的 prompt 还在启动时换掉锁对象，
        // 会让新 prompt 与它并行进入同一 session；只在 close() 统一清理。
        if (runtime != null) {
            shutdownRuntime(sessionId, runtime);
        }
    }

    /**
     * 显式停止：摘除 runtime 与 generation，再让 runtime 把在途轮次收口为 STOPPED。
     *
     * <p>不结束 Session；下一轮仍用同一 sessionId 启动新 Runtime 并 resume。
     */
    @Override
    public boolean stop(String sessionId) {
        if (closed.get()) {
            return false;
        }
        KernelRuntime runtime;
        synchronized (lockFor(sessionId)) {
            runtime = runtimes.remove(sessionId);
            runtimeGenerations.remove(sessionId);
            desiredGenerations.remove(sessionId);
            lastUsed.remove(sessionId);
        }
        if (runtime == null) {
            return false;
        }
        log.info("runtime stopped session={}", sessionId);
        stopRuntime(sessionId, runtime);
        return true;
    }

    /**
     * 关闭空闲超过 {@code cutoff} 的 Runtime；返回关闭数。
     *
     * <p>只回收空闲进程，不结束 Session，也不清 desired generation：
     * idle 不是显式停止，之前未生效的模型变更下一次仍要生效。
     */
    public int reapIdle(Instant cutoff) {
        if (closed.get()) {
            return 0;
        }
        int reaped = 0;
        for (String sessionId : List.copyOf(runtimes.keySet())) {
            KernelRuntime toClose = null;
            synchronized (lockFor(sessionId)) {
                if (closed.get()) {
                    break;
                }
                KernelRuntime runtime = runtimes.get(sessionId);
                if (runtime == null) {
                    continue;
                }
                Instant last = lastUsed.getOrDefault(sessionId, Instant.MIN);
                if (last.isAfter(cutoff)) {
                    continue;
                }
                if (runtime.isAlive() && runtime.isBusy()) {
                    continue;
                }
                if (runtimes.remove(sessionId, runtime)) {
                    runtimeGenerations.remove(sessionId);
                    lastUsed.remove(sessionId);
                    toClose = runtime;
                }
            }
            // 进程收尾可能阻塞；锁内只摘除，避免卡住同 Session 的新 submit。
            if (toClose != null) {
                reaped++;
                log.info("runtime reaped session={}", sessionId);
                shutdownRuntime(sessionId, toClose);
            }
        }
        return reaped;
    }

    /** 当前注册的 Runtime 数，供 health 使用。 */
    public int activeRuntimes() {
        return runtimes.size();
    }

    @Override
    public void invalidate(String sessionId) {
        desiredGenerations.merge(sessionId, 1L, Long::sum);
    }

    /** 只关闭仍是这个实例的 runtime，避免误关同 key 上被重新创建的实例。 */
    private void closeRuntime(String sessionId, KernelRuntime expected) {
        if (runtimes.remove(sessionId, expected)) {
            runtimeGenerations.remove(sessionId);
            lastUsed.remove(sessionId);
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

    private void shutdownRuntime(String sessionId, KernelRuntime runtime, Duration grace) {
        try {
            runtime.shutdown(sessionId, grace);
        } catch (RuntimeException failure) {
            log.warn("shutdown {} failed within grace: {}", sessionId, failure.getMessage());
            forceCloseRuntime(sessionId, runtime);
        }
    }

    private void forceCloseRuntime(String sessionId, KernelRuntime runtime) {
        try {
            runtime.forceClose(sessionId);
        } catch (RuntimeException failure) {
            log.warn("force close {} failed: {}", sessionId, failure.getMessage());
        }
    }

    private void stopRuntime(String sessionId, KernelRuntime runtime) {
        try {
            runtime.stop(sessionId);
        } catch (RuntimeException failure) {
            log.warn("stop {} failed: {}", sessionId, failure.getMessage());
            shutdownRuntime(sessionId, runtime);
        }
    }

    /** 关闭注册表；默认给 10s 让 Runtime 收尾。 */
    public void close() {
        close(Duration.ofSeconds(10));
    }

    /**
     * 在全局截止时间内关闭注册表；之后不能再启动新 Runtime。
     *
     * <p>剩余时间用完的 Runtime 直接强杀，避免多个卡住的进程把停机拖过宽限期。
     */
    public void close(Duration grace) {
        if (grace == null || grace.isNegative()) {
            throw new IllegalArgumentException("grace 不能为负数");
        }
        closed.set(true);
        long deadline = System.nanoTime() + grace.toNanos();
        while (true) {
            Map.Entry<String, KernelRuntime> entry =
                    runtimes.entrySet().stream().findAny().orElse(null);
            if (entry == null) {
                break;
            }
            // 按实例条件删除：close 与在途 start 交错时，不能误删刚换上的新 runtime。
            if (runtimes.remove(entry.getKey(), entry.getValue())) {
                long remaining = deadline - System.nanoTime();
                if (remaining > 0) {
                    shutdownRuntime(entry.getKey(), entry.getValue(),
                            Duration.ofNanos(remaining));
                } else {
                    forceCloseRuntime(entry.getKey(), entry.getValue());
                }
            }
        }
        runtimeGenerations.clear();
        desiredGenerations.clear();
        lastUsed.clear();
        admissionLocks.clear();
    }
}
