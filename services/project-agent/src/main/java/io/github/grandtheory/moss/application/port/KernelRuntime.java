package io.github.grandtheory.moss.application.port;

/**
 * 一个已启动的会话 Runtime。
 *
 * <p>{@link KernelPort} 表达提交/压缩/关闭；这里补两个本地生命周期动作：
 * 一轮开始前占用 runtime，提交失败时清掉半轮状态。注册表按实例引用识别 runtime，
 * 实现不要重写 {@code equals}/{@code hashCode}。
 */
public interface KernelRuntime extends KernelPort {

    /**
     * 占用 runtime。已有在途轮次时抛 {@link IllegalStateException}，
     * 调用方不能关闭在途 runtime。
     */
    void begin(String runId, TurnObserver observer);

    /** 清掉本轮已失败的状态；不关闭 runtime。调用方必须保证没有其他在途轮次。 */
    void reset();

    /** Runtime 是否还能接收下一轮；注册表在复用前检查。 */
    default boolean isAlive() {
        return true;
    }

    /**
     * 是否有一轮正在执行；注册表在模型切换时用它决定能否关闭。
     *
     * <p>默认 false，给只关心启动/提交语义的测试替身；DSH Runtime 覆写为真实状态。
     */
    default boolean isBusy() {
        return false;
    }
}
