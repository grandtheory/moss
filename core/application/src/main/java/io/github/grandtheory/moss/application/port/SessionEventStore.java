package io.github.grandtheory.moss.application.port;

import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;

/** append-only 会话事件；eventId 幂等。 */
public interface SessionEventStore {

    void append(SessionEvent event);

    List<SessionEvent> listAfter(String sessionId, long seq, int limit);

    /** 某类事件的最新一条；没有时为空。 */
    Optional<SessionEvent> latestOfType(String sessionId, SessionEventType type);
}
