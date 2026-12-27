package io.github.grandtheory.moss.application.audit;

/** 门户生命周期的稳定事件类型；写进 {@code portal_events.event}。 */
public enum PortalEventType {
    LOGIN_SUCCEEDED,
    LOGIN_DENIED,
    LOGOUT,
    HOST_STARTED,
    HOST_START_FAILED,
    HOST_STOPPED,
    HOST_IDLE_REAPED,
    LOCAL_AGENT_INVOKED,
    LOCAL_AGENT_DENIED,
    LOCAL_AGENT_STREAM_SUBSCRIBED
}
