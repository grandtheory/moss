package io.github.grandtheory.moss.domain;

/** session_events 的白名单事件；payload 是 JSON 文本。 */
public enum SessionEventType {
    SESSION_ADOPTED,
    SESSION_ENDED,
    TURN_STARTED,
    TURN_ENDED,
    SPAWN_PROPOSED,
    SPAWN_APPROVED,
    SPAWN_REJECTED,
    WORKER_CREATED,
    TASK_CREATED,
    TASK_UPDATED,
    ATTENTION_CREATED,
    ATTENTION_RESOLVED,
    RESULT_READY
}
