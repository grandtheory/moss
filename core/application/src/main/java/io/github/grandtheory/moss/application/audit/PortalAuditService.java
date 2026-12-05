package io.github.grandtheory.moss.application.audit;

import java.util.Objects;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.PortalEventStore;

/** 生成门户事件 id 并追加到 store；不在这里做脱敏以外的业务判断。 */
public final class PortalAuditService {

    private final PortalEventStore store;
    private final IdGenerator ids;
    private final Clock clock;

    public PortalAuditService(PortalEventStore store, IdGenerator ids, Clock clock) {
        this.store = Objects.requireNonNull(store, "store");
        this.ids = Objects.requireNonNull(ids, "ids");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    public PortalEvent record(
            String tenantId,
            String principalId,
            String provider,
            String subject,
            PortalEventType type,
            String detail) {
        PortalEvent event = new PortalEvent(
                ids.next("pe_"), tenantId, blankToNull(principalId), provider,
                blankToNull(subject), type, blankToNull(detail), clock.now());
        store.append(event);
        return event;
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }
}
