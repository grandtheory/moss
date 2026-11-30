package io.github.grandtheory.moss.application.port;

/**
 * 让下一次 prompt 重新启动 Runtime，不打断在途轮次。
 *
 * <p>模型选择变更用它；具体是关闭进程还是换沙箱由 Runtime 实现决定。
 */
public interface KernelInvalidation {

    void invalidate(String sessionId);
}
