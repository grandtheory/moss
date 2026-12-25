package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;

/** append-only 会话事件；eventId 幂等。 */
public interface SessionEventStore {

    void append(SessionEvent event);

    /** 原子追加一批事件（同一事务）；默认逐个 append，持久化实现应覆盖为事务批量。 */
    default void appendAll(List<SessionEvent> batch) {
        for (SessionEvent event : batch) {
            append(event);
        }
    }

    List<SessionEvent> listAfter(String sessionId, long seq, int limit);

    /** 某类事件的最新一条；没有时为空。 */
    Optional<SessionEvent> latestOfType(String sessionId, SessionEventType type);

    /** 按幂等 eventId 查找已存事件；没有时为空。 */
    Optional<SessionEvent> findByEventId(String eventId);

    /** 某会话当前最大 seq；没有事件时为 0。 */
    long latestSeq(String sessionId);
}
