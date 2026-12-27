package io.github.grandtheory.moss.harness.memory;

import java.time.Instant;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import io.github.grandtheory.moss.application.port.AssignmentStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.Session;

/** 契约测试与无数据库模式用的 Assignment 账本。 */
public final class InMemoryAssignmentStore implements AssignmentStore {

    private final SessionStore sessionStore;
    private final Map<String, Assignment> assignments = new ConcurrentHashMap<>();
    private final Map<String, String> requestIndex = new ConcurrentHashMap<>();
    private final Map<String, AssignmentDelivery> deliveries = new ConcurrentHashMap<>();
    private final Map<String, AssignmentReport> reports = new ConcurrentHashMap<>();

    public InMemoryAssignmentStore() {
        this(null);
    }

    public InMemoryAssignmentStore(SessionStore sessionStore) {
        this.sessionStore = sessionStore;
    }

    @Override
    public synchronized Assignment createIfAbsent(Assignment assignment) {
        String requestKey = requestKey(assignment.tenantId(), assignment.principalId(),
                assignment.requestId());
        String existingId = requestIndex.get(requestKey);
        if (existingId != null) {
            return assignments.get(existingId);
        }
        Assignment existing = assignments.putIfAbsent(assignment.assignmentId(), assignment);
        if (existing != null) {
            throw new IllegalStateException("Assignment id 冲突: " + assignment.assignmentId());
        }
        requestIndex.put(requestKey, assignment.assignmentId());
        return assignment;
    }

    @Override
    public Optional<Assignment> find(String assignmentId) {
        return Optional.ofNullable(assignments.get(assignmentId));
    }

    @Override
    public Optional<Assignment> findByRequestId(String tenantId, String principalId,
                                                String requestId) {
        String id = requestIndex.get(requestKey(tenantId, principalId, requestId));
        return id == null ? Optional.empty() : find(id);
    }

    @Override
    public List<Assignment> listByDispatcher(String tenantId, String principalId,
                                             String dispatcherSessionId, int limit) {
        return assignments.values().stream()
                .filter(a -> a.tenantId().equals(tenantId))
                .filter(a -> a.principalId().equals(principalId))
                .filter(a -> a.dispatcherSessionId().equals(dispatcherSessionId))
                .sorted(Comparator.comparing(Assignment::createdAt).reversed()
                        .thenComparing(Assignment::assignmentId))
                .limit(Math.max(0, limit))
                .toList();
    }

    @Override
    public List<Assignment> listByTarget(String tenantId, String principalId,
                                         String targetSessionId, int limit) {
        return assignments.values().stream()
                .filter(a -> a.tenantId().equals(tenantId))
                .filter(a -> a.principalId().equals(principalId))
                .filter(a -> a.targetSessionId().equals(targetSessionId))
                .sorted(Comparator.comparing(Assignment::createdAt).reversed()
                        .thenComparing(Assignment::assignmentId))
                .limit(Math.max(0, limit))
                .toList();
    }

    @Override
    public List<Assignment> listByTask(String tenantId, String principalId,
                                       String taskId, int limit) {
        if (sessionStore == null) {
            return List.of();
        }
        return assignments.values().stream()
                .filter(a -> a.tenantId().equals(tenantId))
                .filter(a -> a.principalId().equals(principalId))
                .filter(a -> taskId.equals(targetTask(a.targetSessionId())))
                .sorted(Comparator.comparing(Assignment::createdAt).reversed()
                        .thenComparing(Assignment::assignmentId))
                .limit(Math.max(0, limit))
                .toList();
    }

    private String targetTask(String targetSessionId) {
        return sessionStore.find(targetSessionId).map(Session::taskId).orElse(null);
    }

    @Override
    public synchronized void updateCancel(Assignment assignment) {
        if (!assignments.containsKey(assignment.assignmentId())) {
            throw new IllegalStateException("Assignment 不存在: " + assignment.assignmentId());
        }
        assignments.put(assignment.assignmentId(), assignment);
    }

    @Override
    public synchronized AssignmentDelivery createDeliveryIfAbsent(AssignmentDelivery delivery) {
        String key = deliveryKey(delivery.assignmentId(), delivery.attemptNo());
        AssignmentDelivery existing = deliveries.get(key);
        if (existing != null) {
            return existing;
        }
        deliveries.put(key, delivery);
        return delivery;
    }

    @Override
    public Optional<AssignmentDelivery> findDelivery(String assignmentId, int attemptNo) {
        return Optional.ofNullable(deliveries.get(deliveryKey(assignmentId, attemptNo)));
    }

    @Override
    public List<AssignmentDelivery> listDeliveries(String assignmentId) {
        return deliveries.values().stream()
                .filter(d -> d.assignmentId().equals(assignmentId))
                .sorted(Comparator.comparingInt(AssignmentDelivery::attemptNo))
                .toList();
    }

    @Override
    public List<AssignmentDelivery> listExpiredUnacked(Instant now, int limit) {
        return deliveries.values().stream()
                .filter(d -> d.dispatchedAt() != null)
                .filter(d -> d.ackedAt() == null)
                .filter(d -> d.reconciledAt() == null)
                .filter(d -> d.leaseExpiresAt() == null || !d.leaseExpiresAt().isAfter(now))
                .sorted(Comparator.comparing(AssignmentDelivery::dispatchedAt)
                        .thenComparing(AssignmentDelivery::deliveryId))
                .limit(Math.max(0, limit))
                .toList();
    }

    @Override
    public synchronized void updateDelivery(AssignmentDelivery delivery) {
        String key = deliveryKey(delivery.assignmentId(), delivery.attemptNo());
        if (!deliveries.containsKey(key)) {
            throw new IllegalStateException("Delivery 不存在: " + delivery.deliveryId());
        }
        deliveries.put(key, delivery);
    }

    @Override
    public synchronized AssignmentReport appendReport(AssignmentReport report) {
        String key = reportKey(report.assignmentId(), report.messageId());
        AssignmentReport existing = reports.get(key);
        if (existing != null) {
            return existing;
        }
        reports.put(key, report);
        return report;
    }

    @Override
    public Optional<AssignmentReport> findReport(String assignmentId, String messageId) {
        return Optional.ofNullable(reports.get(reportKey(assignmentId, messageId)));
    }

    @Override
    public List<AssignmentReport> listReports(String assignmentId) {
        return reports.values().stream()
                .filter(r -> r.assignmentId().equals(assignmentId))
                .sorted(Comparator.comparing(AssignmentReport::reportedAt)
                        .thenComparing(AssignmentReport::reportId))
                .toList();
    }

    @Override
    public Optional<AssignmentReport> latestReport(String assignmentId) {
        return reports.values().stream()
                .filter(r -> r.assignmentId().equals(assignmentId))
                .max(Comparator.comparing(AssignmentReport::reportedAt)
                        .thenComparing(AssignmentReport::reportId));
    }

    private static String requestKey(String tenantId, String principalId, String requestId) {
        return tenantId + "\u0000" + principalId + "\u0000" + requestId;
    }

    private static String deliveryKey(String assignmentId, int attemptNo) {
        return assignmentId + "\u0000" + attemptNo;
    }

    private static String reportKey(String assignmentId, String messageId) {
        return assignmentId + "\u0000" + messageId;
    }
}
