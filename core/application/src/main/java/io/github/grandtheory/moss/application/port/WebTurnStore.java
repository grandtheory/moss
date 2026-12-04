package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.application.audit.WebTurn;

/**
 * Web turn 审计：授权时落一条，结束时收口。
 *
 * <p>按 {@code (session_id, dsh_turn)} 唯一；同一 turn 的多次 pre-step 授权幂等。
 * 不保存消息正文、工具参数原文。
 */
public interface WebTurnStore {

    /** 记录授权；同一 turnId 已存在时保持不变。 */
    void authorized(WebTurn turn);

    /** 记录终态；不存在的 turnId 忽略。 */
    void ended(String turnId, String status, Instant at);

    /**
     * 按 {@code (sessionId, dshTurn)} 收口；用于 Control/Host 重启后 turnIds 已丢失、
     * 但 DSH resume 补发 interrupted turn/end 的场景。
     */
    default void endedBySessionTurn(
            String sessionId, long dshTurn, String status, Instant at) {
    }

    Optional<WebTurn> find(String turnId);
}
