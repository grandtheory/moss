package io.github.grandtheory.moss.application;

import java.util.Collection;
import java.util.EnumMap;
import java.util.Map;

import io.github.grandtheory.moss.domain.SessionState;
import io.github.grandtheory.moss.domain.SessionStatus;

/**
 * 会话状态分桶与计数；纯函数，不依赖存储、事件或 Control。
 *
 * <p>新增/调整状态只需改这里与 {@link SessionState}，并补 SessionStateProjectorTest。
 */
public final class SessionStateProjector {

    private SessionStateProjector() {
    }

    public static SessionState state(SessionStatus status,
                                     boolean running,
                                     boolean hasOpenAttention,
                                     boolean hasOpenQuestions,
                                     boolean lastTurnCompleted) {
        if (status == SessionStatus.ENDED) {
            return SessionState.ENDED;
        }
        if (running) {
            return SessionState.RUNNING;
        }
        if (hasOpenAttention) {
            return SessionState.NEEDS;
        }
        if (hasOpenQuestions) {
            return SessionState.WAITING_INPUT;
        }
        if (status == SessionStatus.DORMANT) {
            return SessionState.DORMANT;
        }
        if (lastTurnCompleted) {
            return SessionState.COMPLETED_UNREAD;
        }
        return SessionState.IDLE;
    }

    public static Map<SessionState, Integer> counts(Collection<SessionState> states) {
        Map<SessionState, Integer> counts = new EnumMap<>(SessionState.class);
        for (SessionState value : SessionState.values()) {
            counts.put(value, 0);
        }
        if (states != null) {
            for (SessionState state : states) {
                if (state != null) {
                    counts.merge(state, 1, Integer::sum);
                }
            }
        }
        return counts;
    }
}
