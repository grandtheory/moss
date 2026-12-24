package io.github.grandtheory.moss.application.port;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentDelivery;
import io.github.grandtheory.moss.domain.AssignmentReport;

/** Assignment 账本的控制事实存储；PG 与内存实现跑同一契约。 */
public interface AssignmentStore {

    /** 按 (tenant, principal, requestId) 幂等创建；已存在时返回已有行。 */
    Assignment createIfAbsent(Assignment assignment);

    Optional<Assignment> find(String assignmentId);

    Optional<Assignment> findByRequestId(String tenantId, String principalId, String requestId);

    List<Assignment> listByDispatcher(String tenantId, String principalId,
                                      String dispatcherSessionId, int limit);

    List<Assignment> listByTarget(String tenantId, String principalId,
                                  String targetSessionId, int limit);

    List<Assignment> listByTask(String tenantId, String principalId, String taskId, int limit);

    void updateCancel(Assignment assignment);

    /** 按 (assignmentId, attemptNo) 幂等创建；已存在时返回已有行。 */
    AssignmentDelivery createDeliveryIfAbsent(AssignmentDelivery delivery);

    Optional<AssignmentDelivery> findDelivery(String assignmentId, int attemptNo);

    List<AssignmentDelivery> listDeliveries(String assignmentId);

    /** 已发出、未 ack、lease 过期（或未设）且尚未 reconcile 的投递；启动对账用。 */
    List<AssignmentDelivery> listExpiredUnacked(Instant now, int limit);

    void updateDelivery(AssignmentDelivery delivery);

    /** 按 (assignmentId, messageId) 幂等追加；重复时返回已有行。 */
    AssignmentReport appendReport(AssignmentReport report);

    Optional<AssignmentReport> findReport(String assignmentId, String messageId);

    List<AssignmentReport> listReports(String assignmentId);

    Optional<AssignmentReport> latestReport(String assignmentId);
}
