package io.github.grandtheory.moss.projectagent.turns;

import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import io.github.grandtheory.moss.application.port.TurnEvent;
import io.github.grandtheory.moss.application.port.TurnResult;

/** 会话轮次执行端口；生产实现委托 MossServer.submitSession / stopSession。 */
public interface TurnExecutor {

    TurnResult submit(String tenantId, String principalId, String sessionId, String text,
                      Consumer<TurnEvent> events, Runnable onAccepted);

    /** 可带取消检查的提交；默认委托旧方法，生产实现必须在内核 prompt 前检查。 */
    default TurnResult submit(String tenantId, String principalId, String sessionId, String text,
                              Consumer<TurnEvent> events, Runnable onAccepted,
                              BooleanSupplier cancelled) {
        return submit(tenantId, principalId, sessionId, text, events, onAccepted);
    }

    /** 停止会话 Runtime；没有可停止 Runtime 时返回 false。 */
    boolean stop(String sessionId);
}
