package io.github.grandtheory.moss.application.port;

/** 一轮结束的回调；内核在终态到达时调用一次。 */
@FunctionalInterface
public interface TurnObserver {

    void onFinished(TurnResult result);
}
