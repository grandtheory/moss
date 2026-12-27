package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.MainWakeupStore;
import io.github.grandtheory.moss.domain.MainWakeup;
import io.github.grandtheory.moss.domain.MainWakeupStatus;

public final class InMemoryMainWakeupStore implements MainWakeupStore {

    private final Map<String, MainWakeup> wakeups = new ConcurrentHashMap<>();

    @Override
    public synchronized MainWakeup createIfAbsent(MainWakeup wakeup) {
        for (MainWakeup existing : wakeups.values()) {
            if (existing.assignmentId().equals(wakeup.assignmentId())
                    && existing.reportId().equals(wakeup.reportId())) {
                return existing;
            }
        }
        wakeups.put(wakeup.wakeupId(), wakeup);
        return wakeup;
    }

    @Override
    public Optional<MainWakeup> find(String wakeupId) {
        return Optional.ofNullable(wakeups.get(wakeupId));
    }

    @Override
    public List<MainWakeup> listByMainSession(String tenantId, String principalId,
                                              String mainSessionId, int limit) {
        return wakeups.values().stream()
                .filter(w -> w.tenantId().equals(tenantId))
                .filter(w -> w.principalId().equals(principalId))
                .filter(w -> w.mainSessionId().equals(mainSessionId))
                .sorted(Comparator.comparing(MainWakeup::createdAt))
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized Optional<MainWakeup> claimNext(String tenantId, String principalId,
                                                       String mainSessionId, String runtimeId,
                                                       String claimId, Instant now,
                                                       Instant leaseUntil) {
        return wakeups.values().stream()
                .filter(w -> w.tenantId().equals(tenantId) && w.principalId().equals(principalId))
                .filter(w -> w.mainSessionId().equals(mainSessionId))
                .filter(w -> w.attempts() < MainWakeup.MAX_ATTEMPTS)
                .filter(w -> w.status() == MainWakeupStatus.PENDING
                        || (w.status() == MainWakeupStatus.CLAIMED && w.leaseUntil() != null
                        && !w.leaseUntil().isAfter(now)))
                .sorted(Comparator.comparing(MainWakeup::createdAt))
                .findFirst()
                .map(w -> {
                    MainWakeup claimed = new MainWakeup(
                            w.wakeupId(), w.tenantId(), w.principalId(), w.mainSessionId(),
                            w.assignmentId(), w.reportId(), MainWakeupStatus.CLAIMED,
                            w.attempts() + 1, runtimeId, claimId, now, leaseUntil,
                            w.createdAt(), w.deliveredAt());
                    wakeups.put(w.wakeupId(), claimed);
                    return claimed;
                });
    }

    @Override
    public synchronized boolean updateIfClaim(MainWakeup next, String claimId) {
        MainWakeup current = wakeups.get(next.wakeupId());
        if (current == null || !claimId.equals(current.claimId())) {
            return false;
        }
        wakeups.put(next.wakeupId(), next);
        return true;
    }
}
