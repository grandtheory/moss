package io.github.grandtheory.moss.application.port;

import io.github.grandtheory.moss.application.audit.PortalEvent;

/** 门户审计事实；只追加，不更新、不删除。 */
public interface PortalEventStore {

    void append(PortalEvent event);
}
