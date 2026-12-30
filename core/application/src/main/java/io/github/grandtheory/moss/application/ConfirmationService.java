package io.github.grandtheory.moss.application;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.audit.PortalEventType;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.ConfirmationCodec;
import io.github.grandtheory.moss.application.port.ConfirmationStore;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.NodeConnectionPort;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.ConfirmationKind;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationResult;
import io.github.grandtheory.moss.domain.ConfirmationStatus;
import io.github.grandtheory.moss.domain.ConfirmationTarget;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.ProjectDirRules;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Workspace;

/** 主会话创建项目/会话的服务端确认方案：创建、签发凭证、确认、取消、执行认领与收口。 */
public final class ConfirmationService {

    public static final int BRIEF_MAX_CODE_POINTS = 4000;

    private final ConfirmationStore store;
    private final ConfirmationCodec codec;
    private final TaskStore tasks;
    private final SessionStore sessions;
    private final NodeRegistryService registry;
    private final NodePreferenceService preferences;
    private final IdGenerator ids;
    private final Clock clock;
    private final NodePolicy policy;
    private final PortalAuditService audit;
    private final SecureRandom random = new SecureRandom();

    public ConfirmationService(ConfirmationStore store, ConfirmationCodec codec,
                               TaskStore tasks, SessionStore sessions,
                               NodeRegistryService registry, NodePreferenceService preferences,
                               IdGenerator ids, Clock clock, NodePolicy policy,
                               PortalAuditService audit) {
        this.store = store;
        this.codec = codec;
        this.tasks = tasks;
        this.sessions = sessions;
        this.registry = registry;
        this.preferences = preferences;
        this.ids = ids;
        this.clock = clock;
        this.policy = policy == null ? NodePolicy.defaults() : policy;
        this.audit = audit;
    }

    public record ProposalView(
            String proposalId, String planId, String batchId, int targetIndex,
            String kind, String status, String title, String description,
            String label, String brief, String taskId, String taskTitle,
            String nodeId, String nodeName, String nodeStatus, String nodeReason,
            String mossHome, String projectDir, String proposedTaskId,
            String proposedSessionId, String anchorMessageId, String anchorTurn,
            Instant createdAt, Instant expiresAt, Instant confirmedAt, Instant completedAt,
            String errorCode, String errorMessage, ConfirmationResult result) {
    }

    public record ProposalEdits(String title, String description, String nodeId,
                                String taskId, String brief) {
        public static ProposalEdits none() {
            return new ProposalEdits(null, null, null, null, null);
        }
    }

    public record TokenIssued(String token, Instant expiresAt) {
    }

    public record ClaimedExecution(ConfirmationProposal proposal, String claimId) {
    }

    public ConfirmationProposal createProposal(Principal principal, Workspace workspace,
                                               String mainSessionId, ConfirmationKind kind,
                                               ConfirmationTarget draft, String planId,
                                               String batchId, int targetIndex) {
        Session main = sessions.find(mainSessionId)
                .orElseThrow(() -> new ConfirmationException(
                        ConfirmationException.INVALID, "主会话不存在", "mainSessionId"));
        if (!main.scope().tenantId().equals(principal.tenantId())
                || !main.scope().principalId().equals(principal.principalId())
                || !main.scope().workspaceId().equals(workspace.workspaceId())
                || main.role() != SessionRole.MAIN) {
            throw new ConfirmationException(ConfirmationException.ACCESS_DENIED,
                    "只有当前 Principal 的 MAIN 会话可以创建确认方案");
        }
        Instant now = clock.now();
        String proposalId = ids.next("cp_");
        ConfirmationTarget target = normalizeDraft(principal, workspace, kind, draft, proposalId);
        ConfirmationProposal proposal = new ConfirmationProposal(
                proposalId, planId, batchId, targetIndex, principal.tenantId(),
                principal.principalId(), workspace.workspaceId(), mainSessionId, kind,
                ConfirmationStatus.PENDING, codec.encodeTarget(target), null,
                now.plus(policy.proposalTtl()), now, null, null, null, null, null,
                null, null, null);
        return store.create(proposal);
    }

    private ConfirmationTarget normalizeDraft(Principal principal, Workspace workspace,
                                              ConfirmationKind kind, ConfirmationTarget draft,
                                              String proposalId) {
        if (draft == null) {
            throw new ConfirmationException(ConfirmationException.INVALID, "缺少方案目标");
        }
        if (kind == ConfirmationKind.CREATE_PROJECT) {
            if (draft.brief() != null && !draft.brief().isBlank()) {
                throw new ConfirmationException(ConfirmationException.INVALID,
                        "新建项目方案不包含本次任务", "brief");
            }
            String title = draft.title() == null ? "" : draft.title().trim();
            if (title.isEmpty()) {
                throw new ConfirmationException(ConfirmationException.INVALID,
                        "项目名称不能为空", "title");
            }
            String description = normalizeDescription(draft.description());
            NodeRegistryService.NodeRef ref = preferences.resolveForNewProject(
                    principal.tenantId(), principal.principalId(), draft.nodeId());
            return new ConfirmationTarget(title, description, null, null, null, null,
                    ref.nodeId(), ProjectDirRules.autoDir(title),
                    draft.proposedTaskId() == null || draft.proposedTaskId().isBlank()
                            ? ids.next("t_") : draft.proposedTaskId(),
                    null, null, null, draft.anchorMessageId(), draft.anchorTurn());
        }
        // NEW_SESSION
        String taskId = draft.taskId() == null ? "" : draft.taskId().trim();
        Task task = requireTask(principal, workspace, taskId);
        requireTaskNodeUsable(principal, task);
        String brief = normalizeBriefRequired(draft.brief());
        String label = draft.label() == null || draft.label().isBlank()
                ? task.title() : draft.label().trim();
        if (label.codePointCount(0, label.length()) > 200) {
            throw new ConfirmationException(ConfirmationException.INVALID,
                    "会话名称最多 200 字符", "label");
        }
        return new ConfirmationTarget(null, null, label, brief, task.taskId(), draft.taskRef(),
                task.nodeId(), task.projectDir(),
                null,
                draft.proposedSessionId() == null || draft.proposedSessionId().isBlank()
                        ? ids.next("s_") : draft.proposedSessionId(),
                ids.next("req_"), ids.next("msg_"), draft.anchorMessageId(), draft.anchorTurn());
    }

    public Optional<ProposalView> view(String tenantId, String principalId, String proposalId) {
        return store.find(proposalId)
                .filter(p -> p.tenantId().equals(tenantId) && p.principalId().equals(principalId))
                .map(this::view);
    }

    public List<ProposalView> listForMain(String tenantId, String principalId,
                                          String mainSessionId, int limit) {
        Session main = sessions.find(mainSessionId).orElse(null);
        if (main == null || !main.scope().tenantId().equals(tenantId)
                || !main.scope().principalId().equals(principalId)
                || main.role() != SessionRole.MAIN) {
            throw new ConfirmationException(ConfirmationException.ACCESS_DENIED,
                    "主会话不存在或无权访问");
        }
        Instant now = clock.now();
        List<ProposalView> result = new ArrayList<>();
        for (ConfirmationProposal proposal : store.listByMainSession(
                tenantId, principalId, mainSessionId, limit)) {
            ConfirmationProposal current = expireIfNeeded(proposal, now);
            result.add(view(current));
        }
        return result;
    }

    public TokenIssued issueBrowserToken(String tenantId, String principalId,
                                         String proposalId) {
        Instant now = clock.now();
        ConfirmationProposal proposal = requireOwned(tenantId, principalId, proposalId);
        if (proposal.expired(now)) {
            ConfirmationProposal expired = expireIfNeeded(proposal, now);
            throw new ConfirmationException(ConfirmationException.EXPIRED,
                    "方案已过期，请让主会话重新生成。");
        }
        if (proposal.status() == ConfirmationStatus.EXECUTING) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案正在执行");
        }
        if (proposal.status() != ConfirmationStatus.PENDING) {
            throw terminalError(proposal);
        }
        String token = randomToken();
        ConfirmationProposal next = copy(proposal, ConfirmationStatus.PENDING,
                proposal.payloadJson(), sha256(token), proposal.createdAt(), proposal.confirmedAt(),
                proposal.completedAt(), null, null, null, proposal.errorCode(),
                proposal.errorMessage(), proposal.resultJson());
        if (!store.updateIfPending(next)) {
            throw conflict(requireOwned(tenantId, principalId, proposalId));
        }
        return new TokenIssued(token, proposal.expiresAt());
    }

    public ConfirmationProposal confirm(Principal principal, Workspace workspace,
                                        String proposalId, String token, ProposalEdits edits) {
        Instant now = clock.now();
        ConfirmationProposal proposal = requireOwned(principal.tenantId(),
                principal.principalId(), proposalId);
        if (proposal.expired(now)) {
            expireIfNeeded(proposal, now);
            throw new ConfirmationException(ConfirmationException.EXPIRED,
                    "方案已过期，请让主会话重新生成。");
        }
        if (proposal.status() == ConfirmationStatus.EXECUTING) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案正在执行");
        }
        if (proposal.status() != ConfirmationStatus.PENDING) {
            throw terminalError(proposal);
        }
        if (token == null || token.isBlank() || proposal.confirmTokenHash() == null
                || !constantTimeEquals(proposal.confirmTokenHash(), sha256(token))) {
            throw new ConfirmationException(ConfirmationException.TOKEN_INVALID,
                    "确认凭证无效，请重试。");
        }
        ConfirmationTarget current = codec.decodeTarget(proposal.payloadJson());
        ProposalEdits safeEdits = edits == null ? ProposalEdits.none() : edits;
        ConfirmationTarget nextTarget = proposal.kind() == ConfirmationKind.CREATE_PROJECT
                ? applyCreateProjectEdits(principal, workspace, current, safeEdits)
                : applyNewSessionEdits(principal, workspace, current, safeEdits,
                proposal.errorCode());
        String claimSeed = ids.next("clm_");
        ConfirmationProposal next = copy(proposal, ConfirmationStatus.EXECUTING,
                codec.encodeTarget(nextTarget), null, proposal.createdAt(), now,
                proposal.completedAt(), claimSeed, null, null, null, null,
                proposal.resultJson());
        if (!store.updateIfPending(next)) {
            throw conflict(requireOwned(principal.tenantId(), principal.principalId(), proposalId));
        }
        record(principal, proposalId, PortalEventType.NODE_CONFIRMATION_CONFIRMED,
                "{\"kind\":\"" + proposal.kind().wire() + "\"}");
        return next;
    }

    public ConfirmationProposal cancel(String tenantId, String principalId, String proposalId) {
        ConfirmationProposal proposal = requireOwned(tenantId, principalId, proposalId);
        if (proposal.status() == ConfirmationStatus.EXECUTING) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案正在执行，不能取消");
        }
        if (proposal.status().terminal()) {
            return proposal;
        }
        Instant now = clock.now();
        if (proposal.expired(now)) {
            ConfirmationProposal expired = expireIfNeeded(proposal, now);
            return expired;
        }
        ConfirmationProposal next = copy(proposal, ConfirmationStatus.CANCELLED,
                proposal.payloadJson(), null, proposal.createdAt(), proposal.confirmedAt(),
                now, null, null, null, null, null, proposal.resultJson());
        if (!store.updateIfPending(next)) {
            ConfirmationProposal latest = requireOwned(tenantId, principalId, proposalId);
            if (latest.status() == ConfirmationStatus.EXECUTING) {
                throw new ConfirmationException(ConfirmationException.BUSY, "方案正在执行，不能取消");
            }
            return latest;
        }
        record(tenantId, principalId, proposalId,
                PortalEventType.NODE_CONFIRMATION_CANCELLED, "{}");
        return next;
    }

    public Optional<ClaimedExecution> claimNextExecutable(String tenantId, String principalId,
                                                          String mainSessionId,
                                                          String runtimeId) {
        Instant now = clock.now();
        String claimId = ids.next("clm_");
        Optional<ConfirmationProposal> claimed = store.claimExecutable(
                tenantId, principalId, mainSessionId, runtimeId, claimId, now,
                now.plusSeconds(60));
        return claimed.map(proposal -> new ClaimedExecution(proposal, claimId));
    }

    public ConfirmationProposal renewLease(String tenantId, String principalId,
                                           String proposalId, String claimId) {
        ConfirmationProposal proposal = requireOwned(tenantId, principalId, proposalId);
        if (!claimId.equals(proposal.claimId())
                || proposal.status() != ConfirmationStatus.EXECUTING) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案执行租约无效");
        }
        Instant lease = clock.now().plusSeconds(60);
        ConfirmationProposal next = copy(proposal, proposal.status(), proposal.payloadJson(),
                proposal.confirmTokenHash(), proposal.createdAt(), proposal.confirmedAt(),
                proposal.completedAt(), proposal.claimId(), proposal.claimedBy(), lease,
                proposal.errorCode(), proposal.errorMessage(), proposal.resultJson());
        if (!store.updateIfClaim(next, claimId)) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案执行租约无效");
        }
        return next;
    }

    public ConfirmationProposal completeExecution(String tenantId, String principalId,
                                                  String proposalId, String claimId,
                                                  ConfirmationResult result) {
        return finishExecution(tenantId, principalId, proposalId, claimId, true,
                result, null, null);
    }

    public ConfirmationProposal failExecution(String tenantId, String principalId,
                                              String proposalId, String claimId,
                                              String errorCode, String errorMessage,
                                              ConfirmationResult partialResult) {
        return finishExecution(tenantId, principalId, proposalId, claimId, false,
                partialResult, errorCode, errorMessage);
    }

    private ConfirmationProposal finishExecution(String tenantId, String principalId,
                                                 String proposalId, String claimId,
                                                 boolean success, ConfirmationResult result,
                                                 String errorCode, String errorMessage) {
        ConfirmationProposal proposal = requireOwned(tenantId, principalId, proposalId);
        if (proposal.status() != ConfirmationStatus.EXECUTING
                || proposal.claimId() == null || !proposal.claimId().equals(claimId)) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案执行认领已失效");
        }
        Instant now = clock.now();
        String resultJson = result == null
                ? (success ? codec.encodeResult(new ConfirmationResult(
                        null, null, null, null, null, "执行完成")) : proposal.resultJson())
                : codec.encodeResult(result);
        ConfirmationProposal next;
        if (success) {
            next = copy(proposal, ConfirmationStatus.CONFIRMED, proposal.payloadJson(), null,
                    proposal.createdAt(), proposal.confirmedAt(), now, null, null, null,
                    null, null, resultJson);
        } else {
            next = copy(proposal, ConfirmationStatus.PENDING, proposal.payloadJson(), null,
                    proposal.createdAt(), null, null, null, null, null,
                    errorCode == null ? "E_CONFIRMATION_FAILED" : errorCode,
                    errorMessage == null ? "执行失败，请重试" : errorMessage, resultJson);
        }
        if (!store.updateIfClaim(next, claimId)) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案执行认领已失效");
        }
        if (success) {
            record(tenantId, principalId, proposalId,
                    PortalEventType.NODE_CONFIRMATION_EXECUTED,
                    "{\"kind\":\"" + proposal.kind().wire() + "\"}");
        } else {
            record(tenantId, principalId, proposalId,
                    PortalEventType.NODE_CONFIRMATION_FAILED,
                    "{\"errorCode\":\"" + safeJson(next.errorCode()) + "\"}");
        }
        return next;
    }

    public ConfirmationProposal requireExecutionClaim(String tenantId, String principalId,
                                                      String proposalId, String claimId) {
        ConfirmationProposal proposal = requireOwned(tenantId, principalId, proposalId);
        if (proposal.status() != ConfirmationStatus.EXECUTING || claimId == null
                || proposal.claimId() == null || !proposal.claimId().equals(claimId)) {
            throw new ConfirmationException(ConfirmationException.BUSY, "方案执行认领已失效");
        }
        return proposal;
    }

    public ConfirmationTarget target(ConfirmationProposal proposal) {
        return codec.decodeTarget(proposal.payloadJson());
    }

    public ProposalView view(ConfirmationProposal proposal) {
        ConfirmationTarget target = codec.decodeTarget(proposal.payloadJson());
        String nodeId = target.nodeId();
        String taskTitle = null;
        String title = target.title();
        if (proposal.kind() == ConfirmationKind.NEW_SESSION) {
            Task task = target.taskId() == null ? null : tasks.find(target.taskId()).orElse(null);
            if (task != null) {
                nodeId = task.nodeId();
                taskTitle = task.title();
                if (title == null) {
                    title = task.title();
                }
            }
        }
        String nodeName;
        String nodeStatus;
        String nodeReason;
        String mossHome = null;
        if (NodeRegistryService.SERVER_NODE_ID.equals(nodeId)) {
            nodeName = NodeRegistryService.SERVER_NODE_NAME;
            nodeStatus = "online";
            nodeReason = null;
        } else if (nodeId != null) {
            NodeRegistryService.NodeView node = ownedView(proposal, nodeId);
            if (node == null) {
                nodeName = nodeId;
                nodeStatus = "unknown";
                nodeReason = "暂时无法确认节点状态，请稍后重试。";
            } else {
                nodeName = node.name();
                nodeStatus = node.status().wire();
                nodeReason = node.reason();
                mossHome = node.mossHome();
            }
        } else {
            nodeName = null;
            nodeStatus = "unknown";
            nodeReason = null;
        }
        ConfirmationResult result = proposal.resultJson() == null
                ? null : codec.decodeResult(proposal.resultJson());
        return new ProposalView(proposal.proposalId(), proposal.planId(), proposal.batchId(),
                proposal.targetIndex(), proposal.kind().wire(),
                proposal.status().name().toLowerCase(), title, target.description(),
                target.label(), target.brief(), target.taskId(), taskTitle,
                nodeId, nodeName, nodeStatus, nodeReason, mossHome,
                target.projectDir(), target.proposedTaskId(), target.proposedSessionId(),
                target.anchorMessageId(), target.anchorTurn(), proposal.createdAt(), proposal.expiresAt(),
                proposal.confirmedAt(), proposal.completedAt(),
                proposal.errorCode(), proposal.errorMessage(), result);
    }

    private NodeRegistryService.NodeView ownedView(ConfirmationProposal proposal, String nodeId) {
        try {
            return registry.view(registry.requireOwnedNode(
                    proposal.tenantId(), proposal.principalId(), nodeId));
        } catch (NodeException denied) {
            return null;
        }
    }

    private ConfirmationTarget applyCreateProjectEdits(Principal principal, Workspace workspace,
                                                       ConfirmationTarget current,
                                                       ProposalEdits edits) {
        String title = edits.title() != null ? edits.title().trim() : current.title();
        if (title == null || title.isBlank()) {
            throw new ConfirmationException(ConfirmationException.INVALID,
                    "项目名称不能为空", "title");
        }
        String description = edits.description() != null
                ? normalizeDescription(edits.description()) : current.description();
        String nodeKey = edits.nodeId() != null && !edits.nodeId().isBlank()
                ? edits.nodeId() : current.nodeId();
        NodeRegistryService.NodeRef ref = preferences.resolveForNewProject(
                principal.tenantId(), principal.principalId(), nodeKey);
        if (!ref.server() && nodeKey == null) {
            // 未显式指定且偏好不可用时会由 resolveForNewProject 直接报错，不会到这里。
        }
        String proposedTaskId = current.proposedTaskId() == null
                ? ids.next("t_") : current.proposedTaskId();
        return new ConfirmationTarget(title, description, null, null, null, null,
                ref.nodeId(), ProjectDirRules.autoDir(title), proposedTaskId, null,
                null, null, current.anchorMessageId(), current.anchorTurn());
    }

    /** 只有确定在派发前/被节点明确拒绝的失败才换新 requestId；结果未知（超时/内部错误）保留原 ID 幂等重试。 */
    private static boolean definitiveFailure(String errorCode) {
        if (errorCode == null || errorCode.isBlank()) {
            return false;
        }
        return switch (errorCode) {
            // 结果未知（可能已派发/已执行）时保留原 requestId 幂等重试；其余失败换新 ID。
            case "E_NODE_TIMEOUT", "E_NODE_DISPATCH_TIMEOUT", "E_NODE_CONNECTION",
                 "E_INTERNAL", "E_UNAVAILABLE", "E_CONFIRMATION_TIMEOUT",
                 "E_CONFIRMATION_UNKNOWN", "E_CONTROL" -> false;
            default -> true;
        };
    }

    private ConfirmationTarget applyNewSessionEdits(Principal principal, Workspace workspace,
                                                    ConfirmationTarget current,
                                                    ProposalEdits edits,
                                                    String errorCode) {
        boolean retryAfterFailure = definitiveFailure(errorCode);
        String taskId = edits.taskId() != null && !edits.taskId().isBlank()
                ? edits.taskId().trim() : current.taskId();
        Task task = requireTask(principal, workspace, taskId);
        requireTaskNodeUsable(principal, task);
        if (edits.nodeId() != null && !edits.nodeId().isBlank()) {
            String requestedNode = edits.nodeId().trim();
            boolean same = requestedNode.equals(task.nodeId())
                    || ("server".equals(task.nodeId())
                    && (requestedNode.equals("server") || requestedNode.equals("服务器")
                    || requestedNode.equals("服务器（内置）")));
            if (!same) {
                throw new ConfirmationException(ConfirmationException.NODE_FIXED,
                        "运行节点随项目绑定，不可更换", "nodeId");
            }
        }
        String brief = edits.brief() != null
                ? normalizeBriefRequired(edits.brief()) : normalizeBriefRequired(current.brief());
        boolean taskChanged = !task.taskId().equals(current.taskId());
        boolean sessionBroken = "E_SPAWN_ID_MISMATCH".equals(errorCode)
                || "E_ASSIGNMENT_CANCELLED".equals(errorCode);
        String label = current.label() == null || current.label().isBlank() || taskChanged
                ? task.title() : current.label();
        String proposedSessionId = current.proposedSessionId() == null
                || current.proposedSessionId().isBlank() || taskChanged || sessionBroken
                ? ids.next("s_") : current.proposedSessionId();
        boolean rotateIds = retryAfterFailure || taskChanged;
        String requestId = current.requestId() == null || current.requestId().isBlank()
                || rotateIds ? ids.next("req_") : current.requestId();
        String messageId = current.messageId() == null || current.messageId().isBlank()
                || rotateIds ? ids.next("msg_") : current.messageId();
        return new ConfirmationTarget(null, null, label, brief, task.taskId(), null,
                task.nodeId(), task.projectDir(), null, proposedSessionId,
                requestId, messageId, current.anchorMessageId(), current.anchorTurn());
    }

    private Task requireTask(Principal principal, Workspace workspace, String taskId) {
        Task task = tasks.find(taskId).orElse(null);
        if (task == null || !task.tenantId().equals(principal.tenantId())
                || !task.principalId().equals(principal.principalId())
                || !task.workspaceId().equals(workspace.workspaceId()) || task.archived()) {
            throw new ConfirmationException(ConfirmationException.INVALID,
                    "找不到目标项目或项目已归档", "taskId");
        }
        return task;
    }

    private void requireTaskNodeUsable(Principal principal, Task task) {
        registry.requireUsable(principal.tenantId(), principal.principalId(), task.nodeId());
    }

    private String normalizeDescription(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String trimmed = value.trim();
        if (trimmed.codePointCount(0, trimmed.length()) > 8000) {
            throw new ConfirmationException(ConfirmationException.INVALID,
                    "项目描述最多 8000 字符", "description");
        }
        return trimmed;
    }

    private String normalizeBriefRequired(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            throw new ConfirmationException(ConfirmationException.BRIEF_REQUIRED,
                    "本次任务不能为空", "brief");
        }
        if (trimmed.codePointCount(0, trimmed.length()) > BRIEF_MAX_CODE_POINTS) {
            throw new ConfirmationException(ConfirmationException.BRIEF_TOO_LONG,
                    "本次任务最多 4000 字符", "brief");
        }
        return trimmed;
    }

    private ConfirmationProposal expireIfNeeded(ConfirmationProposal proposal, Instant now) {
        if (proposal.status() != ConfirmationStatus.PENDING || !proposal.expired(now)) {
            return proposal;
        }
        ConfirmationProposal expired = copy(proposal, ConfirmationStatus.EXPIRED,
                proposal.payloadJson(), null, proposal.createdAt(), proposal.confirmedAt(),
                proposal.completedAt(), null, null, null, proposal.errorCode(),
                proposal.errorMessage(), proposal.resultJson());
        if (store.updateIfPending(expired)) {
            record(proposal.tenantId(), proposal.principalId(), proposal.proposalId(),
                    PortalEventType.NODE_CONFIRMATION_EXPIRED, "{}");
            return expired;
        }
        return requireOwned(proposal.tenantId(), proposal.principalId(), proposal.proposalId());
    }

    private ConfirmationProposal requireOwned(String tenantId, String principalId,
                                              String proposalId) {
        return store.find(proposalId)
                .filter(p -> p.tenantId().equals(tenantId) && p.principalId().equals(principalId))
                .orElseThrow(() -> new ConfirmationException(
                        ConfirmationException.NOT_FOUND, "确认方案不存在"));
    }

    private ConfirmationException terminalError(ConfirmationProposal proposal) {
        return switch (proposal.status()) {
            case EXPIRED -> new ConfirmationException(ConfirmationException.EXPIRED,
                    "方案已过期，请让主会话重新生成。");
            case CANCELLED -> new ConfirmationException(ConfirmationException.USED,
                    "方案已取消");
            default -> new ConfirmationException(ConfirmationException.USED,
                    "方案已确认或已处理");
        };
    }

    private ConfirmationException conflict(ConfirmationProposal latest) {
        if (latest.expired(clock.now())) {
            expireIfNeeded(latest, clock.now());
            return new ConfirmationException(ConfirmationException.EXPIRED,
                    "方案已过期，请让主会话重新生成。");
        }
        if (latest.status() == ConfirmationStatus.EXECUTING) {
            return new ConfirmationException(ConfirmationException.BUSY, "方案正在执行");
        }
        return terminalError(latest);
    }

    private static ConfirmationProposal copy(ConfirmationProposal p, ConfirmationStatus status,
                                             String payloadJson, String tokenHash,
                                             Instant createdAt, Instant confirmedAt,
                                             Instant completedAt, String claimId,
                                             String claimedBy, Instant leaseUntil,
                                             String errorCode, String errorMessage,
                                             String resultJson) {
        return new ConfirmationProposal(p.proposalId(), p.planId(), p.batchId(),
                p.targetIndex(), p.tenantId(), p.principalId(), p.workspaceId(),
                p.mainSessionId(), p.kind(), status, payloadJson, tokenHash,
                p.expiresAt(), createdAt, confirmedAt, completedAt, claimId,
                claimedBy, leaseUntil, errorCode, errorMessage, resultJson);
    }

    private void record(Principal principal, String proposalId, PortalEventType type, String detail) {
        record(principal.tenantId(), principal.principalId(), proposalId, type, detail);
    }

    private void record(String tenantId, String principalId, String proposalId,
                        PortalEventType type, String detail) {
        if (audit == null || tenantId == null) {
            return;
        }
        audit.record(tenantId, principalId, "moss-node", proposalId, type, detail);
    }

    private String randomToken() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return java.util.HexFormat.of().formatHex(digest.digest(
                    value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static boolean constantTimeEquals(String left, String right) {
        if (left == null || right == null) {
            return false;
        }
        return MessageDigest.isEqual(left.getBytes(StandardCharsets.UTF_8),
                right.getBytes(StandardCharsets.UTF_8));
    }

    private static String safeJson(String value) {
        return value == null ? "" : value.replace("\\", "\\\\").replace("\"", "\\\"");
    }
}
