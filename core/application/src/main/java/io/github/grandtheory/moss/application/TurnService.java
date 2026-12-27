package io.github.grandtheory.moss.application;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.KernelPort;
import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnObserver;
import io.github.grandtheory.moss.application.port.TurnResult;
import io.github.grandtheory.moss.domain.TenancyRules;

/**
 * 一轮的入口：先按归属链鉴权，再把本轮交给 Runtime，等终态。
 *
 * <p>鉴权发生在派发之前；Runtime 启动后的文件访问由文件系统权限负责，
 * 这里不做逐次 IO 的网关鉴权（ADR 0001）。
 */
public final class TurnService {

    private static final Logger log = LoggerFactory.getLogger(TurnService.class);
    private static final Duration DEFAULT_TIMEOUT = Duration.ofMinutes(5);

    private final KernelPort kernel;
    private final IdGenerator ids;
    private final Duration timeout;

    public TurnService(KernelPort kernel, IdGenerator ids) {
        this(kernel, ids, DEFAULT_TIMEOUT);
    }

    public TurnService(KernelPort kernel, IdGenerator ids, Duration timeout) {
        if (timeout == null || timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("timeout 必须是正数");
        }
        this.kernel = kernel;
        this.ids = ids;
        this.timeout = timeout;
    }

    /** 跑一轮；成功、失败、超时都以 {@link TurnResult} 或异常收口。 */
    public TurnResult run(TenancyContext context, String text) {
        return run(context, text, event -> {
        });
    }

    /**
     * 跑一轮，并把本轮事件交给 {@code events}。
     *
     * <p>事件回调在 Runtime 的读取线程上执行；回调抛错只记日志，不能打断这一轮。
     */
    public TurnResult run(TenancyContext context, String text, Consumer<TurnEvent> events) {
        return run(context, text, events, null);
    }

    /**
     * 跑一轮，并把本轮事件交给 {@code events}；内核受理 prompt 后回调 {@code onAccepted}。
     *
     * <p>{@code kernel.prompt} 返回表示 Runtime 已接收本轮（DSH 的 prompt RPC 已回复），
     * 终态仍由后续 turn/end 事件给出。回调异常只记日志，不改变本轮状态。
     */
    public TurnResult run(TenancyContext context, String text, Consumer<TurnEvent> events,
                          Runnable onAccepted) {
        return run(context, text, events, onAccepted, null);
    }

    /**
     * 同 {@link #run(TenancyContext, String, Consumer, Runnable)}，并在真正向内核提交 prompt 前
     * 调用 {@code cancelled} 检查；返回 true 时不再启动 Runtime（用于命令受理超时后避免幽灵轮次）。
     */
    public TurnResult run(TenancyContext context, String text, Consumer<TurnEvent> events,
                          Runnable onAccepted, BooleanSupplier cancelled) {
        if (events == null) {
            throw new IllegalArgumentException("events 不能为 null");
        }
        TenancyRules.requireRoutable(
                context.tenant(), context.principal(), context.workspace(), context.agent());
        TenancyRules.requireSessionScope(context.session(), context.tenant(),
                context.principal(), context.workspace(), context.agent());
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException("text 不能为空");
        }

        CompletableFuture<TurnResult> finished = new CompletableFuture<>();
        TurnObserver observer = new TurnObserver() {
            @Override
            public void onFinished(TurnResult result) {
                finished.complete(result);
            }

            @Override
            public void onEvent(TurnEvent event) {
                try {
                    events.accept(event);
                } catch (RuntimeException failure) {
                    // 渠道的写端可能已断开；不能因此中断 Runtime 的事件处理。
                    log.warn("turn event consumer failed type={}: {}",
                            event.type(), failure.getMessage());
                }
            }
        };
        if (cancelled != null && cancelled.getAsBoolean()) {
            throw new TurnExecutionException("turn cancelled before start");
        }
        KernelPort.Prompt prompt = new KernelPort.Prompt(
                ids.next("t_"),
                context.session().sessionId(),
                context.agent().agentId(),
                text,
                observer);
        try {
            kernel.prompt(prompt);
        } catch (RuntimeException failure) {
            throw new TurnExecutionException("提交 turn 失败: " + prompt.runId(), failure);
        }
        if (onAccepted != null) {
            try {
                onAccepted.run();
            } catch (RuntimeException failure) {
                log.warn("turn accepted callback failed run={}: {}",
                        prompt.runId(), failure.getMessage());
            }
        }
        return await(prompt, finished);
    }

    private TurnResult await(KernelPort.Prompt prompt, CompletableFuture<TurnResult> finished) {
        try {
            return finished.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException timeoutFailure) {
            // 超时后不能继续复用这个 Runtime：下一轮可能撞上半轮状态。
            kernel.shutdown(prompt.sessionId());
            throw new TurnExecutionException("turn 超时: " + prompt.runId(), timeoutFailure);
        } catch (InterruptedException interrupted) {
            // 与超时一致：不知道内核是否还在跑，不能把这个 Runtime 留给下一轮。
            kernel.shutdown(prompt.sessionId());
            Thread.currentThread().interrupt();
            throw new TurnExecutionException("等待 turn 被中断: " + prompt.runId(), interrupted);
        } catch (ExecutionException failed) {
            throw new TurnExecutionException("turn 执行失败: " + prompt.runId(), failed.getCause());
        }
    }
}
