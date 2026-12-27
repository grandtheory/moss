package io.github.grandtheory.moss.application.port;

/** Runtime 的放置/启动策略：本机 DSH、共享沙箱、远程池都只换这个工厂。 */
public interface KernelRuntimeFactory {

    /** 为一个 session 启动新 Runtime；失败抛 RuntimeException。 */
    KernelRuntime start(String sessionId);
}
