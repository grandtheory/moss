package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.MainWakeup;

public interface MainWakeupStore {

    /** 唯一键 (assignment_id, report_id)；已存在返回已有行。 */
    MainWakeup createIfAbsent(MainWakeup wakeup);

    Optional<MainWakeup> find(String wakeupId);

    List<MainWakeup> listByMainSession(String tenantId, String principalId,
                                       String mainSessionId, int limit);

    Optional<MainWakeup> claimNext(String tenantId, String principalId,
                                   String mainSessionId, String runtimeId,
                                   String claimId, Instant now, Instant leaseUntil);

    boolean updateIfClaim(MainWakeup next, String claimId);
}
