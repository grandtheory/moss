package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationStatus;

/** 确认方案持久化；更新方法带状态/claim 校验，避免并发重复确认与重复执行。 */
public interface ConfirmationStore {

    ConfirmationProposal create(ConfirmationProposal proposal);

    Optional<ConfirmationProposal> find(String proposalId);

    List<ConfirmationProposal> listByMainSession(String tenantId, String principalId,
                                                 String mainSessionId, int limit);

    /** 仅当当前为 PENDING 时更新（轮换 token、取消、确认转 EXECUTING、标记过期）。 */
    boolean updateIfPending(ConfirmationProposal next);

    /** 校验 claimId 后更新（execution-result / renew / fail）。 */
    boolean updateIfClaim(ConfirmationProposal next, String claimId);

    /** 认领一个 EXECUTING 且租约为空/过期的方案，写入 claimedBy/claimId/leaseUntil。 */
    Optional<ConfirmationProposal> claimExecutable(String tenantId, String principalId,
                                                   String mainSessionId, String runtimeId,
                                                   String claimId, Instant now, Instant leaseUntil);
}
