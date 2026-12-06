package io.github.grandtheory.moss.application.port;

import java.util.List;

import io.github.grandtheory.moss.domain.SessionEvent;

/** append-only 会话事件；eventId 幂等。 */
public interface SessionEventStore {

    void append(SessionEvent event);

    List<SessionEvent> listAfter(String sessionId, long seq, int limit);
}
