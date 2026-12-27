package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.ConfirmationStore;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationStatus;

public final class InMemoryConfirmationStore implements ConfirmationStore {

    private final Map<String, ConfirmationProposal> proposals = new ConcurrentHashMap<>();

    @Override
    public ConfirmationProposal create(ConfirmationProposal proposal) {
        ConfirmationProposal existing = proposals.putIfAbsent(proposal.proposalId(), proposal);
        if (existing != null) {
            throw new IllegalStateException("确认方案已存在: " + proposal.proposalId());
        }
        return proposal;
    }

    @Override
    public Optional<ConfirmationProposal> find(String proposalId) {
        return Optional.ofNullable(proposals.get(proposalId));
    }

    @Override
    public List<ConfirmationProposal> listByMainSession(String tenantId, String principalId,
                                                        String mainSessionId, int limit) {
        return proposals.values().stream()
                .filter(p -> p.tenantId().equals(tenantId))
                .filter(p -> p.principalId().equals(principalId))
                .filter(p -> p.mainSessionId().equals(mainSessionId))
                .sorted(Comparator.comparing(ConfirmationProposal::createdAt)
                        .thenComparing(ConfirmationProposal::proposalId))
                .limit(limit)
                .toList();
    }

    @Override
    public synchronized boolean updateIfPending(ConfirmationProposal next) {
        ConfirmationProposal current = proposals.get(next.proposalId());
        if (current == null || current.status() != ConfirmationStatus.PENDING) {
            return false;
        }
        proposals.put(next.proposalId(), next);
        return true;
    }

    @Override
    public synchronized boolean updateIfClaim(ConfirmationProposal next, String claimId) {
        ConfirmationProposal current = proposals.get(next.proposalId());
        if (current == null || !claimId.equals(current.claimId())
                || current.status() != ConfirmationStatus.EXECUTING) {
            return false;
        }
        proposals.put(next.proposalId(), next);
        return true;
    }

    @Override
    public synchronized Optional<ConfirmationProposal> claimExecutable(
            String tenantId, String principalId, String mainSessionId,
            String runtimeId, String claimId, Instant now, Instant leaseUntil) {
        return proposals.values().stream()
                .filter(p -> p.tenantId().equals(tenantId) && p.principalId().equals(principalId))
                .filter(p -> p.mainSessionId().equals(mainSessionId))
                .filter(p -> p.status() == ConfirmationStatus.EXECUTING)
                .filter(p -> p.leaseUntil() == null || !p.leaseUntil().isAfter(now))
                .sorted(Comparator.comparing(ConfirmationProposal::confirmedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())))
                .findFirst()
                .map(p -> {
                    ConfirmationProposal claimed = new ConfirmationProposal(
                            p.proposalId(), p.planId(), p.batchId(), p.targetIndex(),
                            p.tenantId(), p.principalId(), p.workspaceId(), p.mainSessionId(),
                            p.kind(), ConfirmationStatus.EXECUTING, p.payloadJson(),
                            p.confirmTokenHash(), p.expiresAt(), p.createdAt(),
                            p.confirmedAt(), p.completedAt(), claimId, runtimeId, leaseUntil,
                            p.errorCode(), p.errorMessage(), p.resultJson());
                    proposals.put(p.proposalId(), claimed);
                    return claimed;
                });
    }
}
