package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.MainWakeupStore;
import io.github.grandtheory.moss.domain.MainWakeup;
import io.github.grandtheory.moss.domain.MainWakeupStatus;

/** 本地终态 Report 唤醒 MAIN 的持久投递：enqueue、认领、ack/释放。 */
public final class MainWakeupService {

    private final MainWakeupStore store;
    private final IdGenerator ids;
    private final Clock clock;

    public MainWakeupService(MainWakeupStore store, IdGenerator ids, Clock clock) {
        this.store = store;
        this.ids = ids;
        this.clock = clock;
    }

    public record Claimed(String claimId, MainWakeup wakeup) {
    }

    public MainWakeup enqueue(String tenantId, String principalId, String mainSessionId,
                              String assignmentId, String reportId) {
        Instant now = clock.now();
        MainWakeup wakeup = new MainWakeup(ids.next("wk_"), tenantId, principalId,
                mainSessionId, assignmentId, reportId, MainWakeupStatus.PENDING, 0,
                null, null, null, null, now, null);
        return store.createIfAbsent(wakeup);
    }

    public Optional<Claimed> claimNext(String tenantId, String principalId,
                                       String mainSessionId, String runtimeId) {
        Instant now = clock.now();
        String claimId = ids.next("clm_");
        return store.claimNext(tenantId, principalId, mainSessionId, runtimeId, claimId,
                now, now.plusSeconds(60)).map(wakeup -> new Claimed(claimId, wakeup));
    }

    public MainWakeup ack(String tenantId, String principalId, String wakeupId,
                          String claimId, boolean delivered, String error) {
        MainWakeup current = store.find(wakeupId)
                .filter(w -> w.tenantId().equals(tenantId) && w.principalId().equals(principalId))
                .orElseThrow(() -> new IllegalStateException("唤醒记录不存在: " + wakeupId));
        if (current.status() == MainWakeupStatus.DELIVERED) {
            return current;
        }
        if (current.claimId() == null || !current.claimId().equals(claimId)) {
            throw new IllegalStateException("唤醒认领已失效: " + wakeupId);
        }
        Instant now = clock.now();
        MainWakeup next;
        if (delivered) {
            next = new MainWakeup(current.wakeupId(), current.tenantId(),
                    current.principalId(), current.mainSessionId(), current.assignmentId(),
                    current.reportId(), MainWakeupStatus.DELIVERED, current.attempts(),
                    current.claimedBy(), current.claimId(), current.claimedAt(),
                    current.leaseUntil(), current.createdAt(), now);
        } else {
            next = new MainWakeup(current.wakeupId(), current.tenantId(),
                    current.principalId(), current.mainSessionId(), current.assignmentId(),
                    current.reportId(), MainWakeupStatus.PENDING, current.attempts(),
                    null, null, null, null, current.createdAt(), null);
        }
        if (!store.updateIfClaim(next, claimId)) {
            throw new IllegalStateException("唤醒认领已失效: " + wakeupId);
        }
        return next;
    }
}
