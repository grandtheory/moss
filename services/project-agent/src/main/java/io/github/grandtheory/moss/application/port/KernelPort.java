package io.github.grandtheory.moss.application.port;

import java.time.Duration;

/**
 * 应用层对执行内核的最小依赖：提交一轮、压缩、关闭。
 *
 * <p>具体是 DSH 子进程、共享沙箱还是远程池，由 {@link KernelRuntimeFactory} 决定；
 * 应用层不认识 DSH 的进程与事件类型。
 */
public interface KernelPort {

    /** 一轮的提交参数；Runtime 已绑定会话，这里只带本轮新增输入。 */
    record Prompt(
            String runId,
            String sessionId,
            String agentId,
            String text,
            TurnObserver observer) {

        public Prompt {
            requireText(runId, "runId");
            requireText(sessionId, "sessionId");
            requireText(agentId, "agentId");
            if (text == null) {
                throw new IllegalArgumentException("text 不能为 null");
            }
            if (observer == null) {
                throw new IllegalArgumentException("observer 不能为 null");
            }
        }

        private static void requireText(String value, String field) {
            if (value == null || value.isBlank()) {
                throw new IllegalArgumentException(field + " 不能为空");
            }
        }
    }

    /**
     * 提交一轮。失败抛 {@link RuntimeException}；同一 Runtime 已有在途轮次时
     * 抛 {@link IllegalStateException}，调用方不能把它当成可回收的 Runtime。
     */
    void prompt(Prompt prompt);

    /** 让内核压缩该会话；阻塞到压缩完成或超时。 */
    void compact(String sessionId);

    /** 关闭该会话的 Runtime。 */
    void shutdown(String sessionId);

    /**
     * 在截止时间内关闭该会话的 Runtime；默认委托无时限版本。
     *
     * <p>宿主优雅停机用剩余宽限期调用；实现应在超时后强杀，不得无限等待。
     */
    default void shutdown(String sessionId, Duration grace) {
        shutdown(sessionId);
    }

    /** 立即强杀该会话的 Runtime；默认委托 {@link #shutdown(String)}。 */
    default void forceClose(String sessionId) {
        shutdown(sessionId);
    }

    /**
     * 用户显式停止：收口在途轮次为 STOPPED，再关闭 Runtime。
     *
     * <p>返回是否确有 Runtime 被停止；没有可停的 Runtime 时返回 {@code false}，
     * 让上层能如实回报停止结果。默认等同 {@link #shutdown(String)} 并返回
     * {@code true}，给不区分停止原因的测试替身；DSH 适配器覆写为
     * “先收口 STOPPED，再关闭进程”。
     */
    default boolean stop(String sessionId) {
        shutdown(sessionId);
        return true;
    }
}
