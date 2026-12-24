package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.AssignmentStore;
import io.github.grandtheory.moss.application.port.AttentionStore;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReport;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AssignmentStage;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;

/** Assignment 的控制面用例：幂等创建、投递/回执事实、取消、派生与对账。 */
public final class AssignmentService {

    private final AssignmentStore assignments;
    private final SessionStore sessions;
    private final AttentionStore attention;
    private final Clock clock;
    private final IdGenerator ids;
    private final NodeRegistryService nodeRegistry;

    public AssignmentService(AssignmentStore assignments, SessionStore sessions,
                             AttentionStore attention, Clock clock, IdGenerator ids) {
        this(assignments, sessions, attention, clock, ids, null);
    }

    public AssignmentService(AssignmentStore assignments, SessionStore sessions,
                             AttentionStore attention, Clock clock, IdGenerator ids,
                             NodeRegistryService nodeRegistry) {
        this.assignments = assignments;
        this.sessions = sessions;
        this.attention = attention;
        this.clock = clock;
        this.ids = ids;
        this.nodeRegistry = nodeRegistry;
    }

    public record CreateResult(Assignment assignment, boolean created) {
    }

    public CreateResult create(String tenantId, String principalId, String workspaceId,
                               String dispatcherSessionId, String targetSessionId,
                               String requestId, AssignmentMode mode, String title,
                               String briefMessageId, String nodeId) {
        String resolvedNode = nodeId == null || nodeId.isBlank()
                ? Assignment.DEFAULT_NODE : nodeId;
        Session dispatcher = sessions.find(dispatcherSessionId)
                .orElseThrow(() -> new AssignmentException(AssignmentException.SESSION_NOT_FOUND,
                        "dispatcher session 不存在: " + dispatcherSessionId));
        requireScope(dispatcher, tenantId, principalId, workspaceId);
        if (dispatcher.role() != SessionRole.MAIN) {
            throw new AssignmentException(AssignmentException.ACCESS_DENIED,
                    "v37 只允许 MAIN 作为 dispatcher");
        }
        Session target = sessions.find(targetSessionId)
                .orElseThrow(() -> new AssignmentException(AssignmentException.SESSION_NOT_FOUND,
                        "target session 不存在: " + targetSessionId));
        requireScope(target, tenantId, principalId, workspaceId);
        if (target.role() != SessionRole.WORKER || target.taskId() == null) {
            throw new AssignmentException(AssignmentException.INVALID,
                    "Assignment 目标必须是项目 WORKER Session");
        }
        if (dispatcherSessionId.equals(targetSessionId)) {
            throw new AssignmentException(AssignmentException.INVALID,
                    "dispatcher 与 target 不能是同一 Session");
        }
        if (!resolvedNode.equals(target.nodeId())) {
            throw new AssignmentException(AssignmentException.NODE_MISMATCH,
                    "Assignment nodeId 与目标 Session 绑定节点不一致");
        }
        if (!Assignment.DEFAULT_NODE.equals(resolvedNode)) {
            if (nodeRegistry == null) {
                throw new AssignmentException(AssignmentException.NODE_NOT_FOUND,
                        "节点未注册: " + resolvedNode);
            }
            try {
                nodeRegistry.requireUsable(tenantId, principalId, resolvedNode);
            } catch (NodeException nodeFailure) {
                String code = switch (nodeFailure.code()) {
                    case NodeException.NOT_FOUND -> AssignmentException.NODE_NOT_FOUND;
                    case NodeException.ACCESS_DENIED -> AssignmentException.ACCESS_DENIED;
                    default -> AssignmentException.NODE_UNAVAILABLE;
                };
                throw new AssignmentException(code, nodeFailure.getMessage());
            }
        }
        Instant now = clock.now();
        Assignment candidate = new Assignment(
                ids.next("asg_"), tenantId, principalId, workspaceId, resolvedNode,
                dispatcherSessionId, targetSessionId, requestId, mode, title, briefMessageId,
                now, null, null, null);
        Assignment stored = assignments.createIfAbsent(candidate);
        boolean created = stored.assignmentId().equals(candidate.assignmentId());
        if (!created && !sameRequest(stored, candidate)) {
            throw new AssignmentException(AssignmentException.CONFLICT,
                    "requestId 已绑定到不同的 Assignment: " + requestId);
        }
        return new CreateResult(stored, created);
    }

    public Optional<Assignment> find(String tenantId, String principalId, String assignmentId) {
        return assignments.find(assignmentId)
                .filter(a -> a.tenantId().equals(tenantId) && a.principalId().equals(principalId));
    }

    /** 节点 probe 对账使用：只按 assignmentId 定位，仍由调用方校验 nodeId。 */
    public Optional<Assignment> findById(String assignmentId) {
        return assignments.find(assignmentId);
    }

    public Optional<Assignment> findByRequestId(String tenantId, String principalId,
                                                String requestId) {
        return assignments.findByRequestId(tenantId, principalId, requestId);
    }

    public List<Assignment> listByDispatcher(String tenantId, String principalId,
                                             String dispatcherSessionId, int limit) {
        return assignments.listByDispatcher(tenantId, principalId, dispatcherSessionId, limit);
    }

    public List<Assignment> listByTarget(String tenantId, String principalId,
                                         String targetSessionId, int limit) {
        return assignments.listByTarget(tenantId, principalId, targetSessionId, limit);
    }

    public List<Assignment> listByTask(String tenantId, String principalId,
                                       String taskId, int limit) {
        return assignments.listByTask(tenantId, principalId, taskId, limit);
    }

    public AssignmentDelivery markDispatched(String tenantId, String principalId,
                                             String assignmentId, String nodeId,
                                             Instant leaseExpiresAt) {
        Assignment assignment = require(tenantId, principalId, assignmentId);
        String resolvedNode = nodeId == null || nodeId.isBlank()
                ? assignment.nodeId() : nodeId;
        if (!resolvedNode.equals(assignment.nodeId())) {
            throw new AssignmentException(AssignmentException.NODE_MISMATCH,
                    "delivery nodeId 与 Assignment 绑定节点不一致");
        }
        Instant now = clock.now();
        AssignmentDelivery existing = assignments.findDelivery(assignmentId, 1).orElse(null);
        if (existing != null) {
            if (existing.dispatchedAt() != null) {
                return existing;
            }
            AssignmentDelivery dispatched = existing.dispatch(now, leaseExpiresAt);
            assignments.updateDelivery(dispatched);
            return dispatched;
        }
        AssignmentDelivery delivery = new AssignmentDelivery(
                ids.next("del_"), assignmentId, resolvedNode, 1, ids.next("lease_"),
                now, null, leaseExpiresAt, null, null, null);
        AssignmentDelivery stored = assignments.createDeliveryIfAbsent(delivery);
        if (!stored.deliveryId().equals(delivery.deliveryId())
                && stored.dispatchedAt() == null) {
            AssignmentDelivery dispatched = stored.dispatch(now, leaseExpiresAt);
            assignments.updateDelivery(dispatched);
            return dispatched;
        }
        return stored;
    }

    public AssignmentDelivery markAcked(String tenantId, String principalId,
                                        String assignmentId) {
        require(tenantId, principalId, assignmentId);
        Instant now = clock.now();
        AssignmentDelivery delivery = assignments.findDelivery(assignmentId, 1)
                .orElseThrow(() -> new AssignmentException(AssignmentException.DELIVERY_NOT_FOUND,
                        "Assignment 尚未 dispatch: " + assignmentId));
        AssignmentDelivery base = delivery.dispatchedAt() == null
                ? delivery.dispatch(now, null) : delivery;
        AssignmentDelivery acked = base.ack(now);
        if (acked != delivery) {
            assignments.updateDelivery(acked);
        }
        return acked;
    }

    public AssignmentDelivery markFailed(String tenantId, String principalId,
                                         String assignmentId, String failureCode) {
        Assignment assignment = require(tenantId, principalId, assignmentId);
        Instant now = clock.now();
        AssignmentDelivery existing = assignments.findDelivery(assignmentId, 1).orElse(null);
        AssignmentDelivery result;
        if (existing != null) {
            if (existing.ackedAt() != null) {
                throw new AssignmentException(AssignmentException.INVALID,
                        "已 acked 的 delivery 不能标记 failed: " + assignmentId);
            }
            AssignmentDelivery failed = existing.fail(now, failureCode);
            if (failed != existing) {
                assignments.updateDelivery(failed);
            }
            result = failed;
        } else {
            AssignmentDelivery delivery = new AssignmentDelivery(
                    ids.next("del_"), assignmentId, assignment.nodeId(), 1, null,
                    null, null, null, null, null, null);
            AssignmentDelivery failed = delivery.fail(now, failureCode);
            AssignmentDelivery stored = assignments.createDeliveryIfAbsent(failed);
            if (stored.failureCode() == null) {
                AssignmentDelivery updated = stored.fail(now, failureCode);
                assignments.updateDelivery(updated);
                result = updated;
            } else {
                result = stored;
            }
        }
        cancel(tenantId, principalId, assignmentId, failureCode);
        return result;
    }

    /** Probe 对账：只给已派发未 ack 的 delivery 写 reconciled 事实，不重发。 */
    public AssignmentDelivery reconcileDelivery(String tenantId, String principalId,
                                                String assignmentId) {
        require(tenantId, principalId, assignmentId);
        AssignmentDelivery existing = assignments.findDelivery(assignmentId, 1).orElse(null);
        if (existing == null || existing.dispatchedAt() == null || existing.ackedAt() != null
                || existing.reconciledAt() != null || existing.failedAt() != null) {
            return existing;
        }
        AssignmentDelivery reconciled = existing.reconcile(clock.now());
        assignments.updateDelivery(reconciled);
        return reconciled;
    }

    public AssignmentReport appendReport(String tenantId, String principalId,
                                         String assignmentId, String messageId,
                                         AssignmentReportKind kind, String summary,
                                         String artifactRefs, String sourceSessionId,
                                         String sourceTurnId) {
        Assignment assignment = require(tenantId, principalId, assignmentId);
        if (!assignment.targetSessionId().equals(sourceSessionId)) {
            throw new AssignmentException(AssignmentException.REPORT_SESSION_MISMATCH,
                    "Report 来源 Session 不是 Assignment 目标");
        }
        String artifacts = artifactRefs == null || artifactRefs.isBlank()
                ? "[]" : artifactRefs.trim();
        if (!artifacts.startsWith("[") || !artifacts.endsWith("]")) {
            throw new AssignmentException(AssignmentException.INVALID,
                    "artifact_refs 必须是 JSON 数组");
        }
        AssignmentReport report = new AssignmentReport(
                ids.next("rp_"), assignmentId, kind, summary, artifacts, clock.now(),
                sourceSessionId, sourceTurnId, messageId);
        return assignments.appendReport(report);
    }

    public Assignment cancel(String tenantId, String principalId, String assignmentId,
                             String reason) {
        Assignment assignment = require(tenantId, principalId, assignmentId);
        if (assignment.cancelled()) {
            return assignment;
        }
        boolean hasTerminalReport = assignments.listReports(assignmentId).stream()
                .anyMatch(report -> report.kind().terminal());
        if (hasTerminalReport) {
            return assignment;
        }
        Assignment cancelled = assignment.cancel(clock.now(), reason);
        assignments.updateCancel(cancelled);
        return cancelled;
    }

    public AssignmentStage stage(String tenantId, String principalId, String assignmentId) {
        Assignment assignment = require(tenantId, principalId, assignmentId);
        return stage(assignment, clock.now());
    }

    public AssignmentStage stage(Assignment assignment, Instant now) {
        List<AssignmentDelivery> deliveries = assignments.listDeliveries(assignment.assignmentId());
        List<AssignmentReport> reports = assignments.listReports(assignment.assignmentId());
        boolean openAttention = attention.hasOpenAssignment(assignment.assignmentId());
        return AssignmentStageProjector.project(assignment, deliveries, reports,
                openAttention, now);
    }

    /** 重启/启动对账：把已发未 ack、lease 过期的 delivery 落 reconciled 事实；不重发。 */
    public int reconcile() {
        Instant now = clock.now();
        List<AssignmentDelivery> stale = assignments.listExpiredUnacked(now, 1000);
        int count = 0;
        for (AssignmentDelivery delivery : stale) {
            AssignmentDelivery updated = delivery.reconcile(now);
            assignments.updateDelivery(updated);
            count++;
        }
        return count;
    }

    public List<AssignmentDelivery> deliveries(String assignmentId) {
        return assignments.listDeliveries(assignmentId);
    }

    public List<AssignmentReport> reports(String assignmentId) {
        return assignments.listReports(assignmentId);
    }

    public Optional<AssignmentReport> latestReport(String assignmentId) {
        return assignments.latestReport(assignmentId);
    }

    private Assignment require(String tenantId, String principalId, String assignmentId) {
        return assignments.find(assignmentId)
                .filter(a -> a.tenantId().equals(tenantId) && a.principalId().equals(principalId))
                .orElseThrow(() -> new AssignmentException(AssignmentException.NOT_FOUND,
                        "Assignment 不存在: " + assignmentId));
    }

    private static void requireScope(Session session, String tenantId, String principalId,
                                     String workspaceId) {
        if (!session.scope().tenantId().equals(tenantId)
                || !session.scope().principalId().equals(principalId)
                || !session.scope().workspaceId().equals(workspaceId)) {
            throw new AssignmentException(AssignmentException.ACCESS_DENIED,
                    "Session 不属于当前 Principal/Workspace");
        }
    }

    private static boolean sameRequest(Assignment left, Assignment right) {
        return left.tenantId().equals(right.tenantId())
                && left.principalId().equals(right.principalId())
                && left.workspaceId().equals(right.workspaceId())
                && left.nodeId().equals(right.nodeId())
                && left.dispatcherSessionId().equals(right.dispatcherSessionId())
                && left.targetSessionId().equals(right.targetSessionId())
                && left.mode() == right.mode()
                && java.util.Objects.equals(left.title(), right.title())
                && java.util.Objects.equals(left.briefMessageId(), right.briefMessageId());
    }
}
