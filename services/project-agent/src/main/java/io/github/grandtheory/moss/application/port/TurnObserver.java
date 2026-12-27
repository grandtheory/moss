package io.github.grandtheory.moss.application.port;

/**
 * 一轮的回调：终态到达时调用一次 {@link #onFinished}；轮次进行中可选地收到原始事件。
 *
 * <p>{@link #onEvent} 是默认空实现，保持既有的 lambda 观察者（只关心终态）不变。
 */
@FunctionalInterface
public interface TurnObserver {

    void onFinished(TurnResult result);

    /** 一轮内的事件；渠道可以转发给 UI，不关心事件的观察者可忽略。 */
    default void onEvent(TurnEvent event) {
    }
}
