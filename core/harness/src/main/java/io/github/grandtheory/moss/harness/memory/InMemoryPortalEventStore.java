package io.github.grandtheory.moss.harness.memory;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import io.github.grandtheory.moss.application.audit.PortalEvent;
import io.github.grandtheory.moss.application.port.PortalEventStore;

/** 进程内门户审计；没有 PG 时的开发/UAT 回退。 */
public final class InMemoryPortalEventStore implements PortalEventStore {

    private final CopyOnWriteArrayList<PortalEvent> events = new CopyOnWriteArrayList<>();

    @Override
    public void append(PortalEvent event) {
        events.add(event);
    }

    /** 测试/本地诊断用；生产不要依赖这个读取面。 */
    public List<PortalEvent> events() {
        return List.copyOf(events);
    }
}
