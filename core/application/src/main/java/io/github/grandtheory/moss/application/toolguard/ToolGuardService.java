package io.github.grandtheory.moss.application.toolguard;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Locale;
import java.util.Optional;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;

/** 平台授权 + 跨 Principal/外部审批；SELF 的 self-consent 归 DSH。 */
public final class ToolGuardService implements ToolAuthorizer {

    private static final Logger log = LoggerFactory.getLogger(ToolGuardService.class);

    private final ToolCatalog catalog;
    private final ToolPermissionStore permissions;
    private final ToolGuardStore store;
    private final TurnLedger turns;
    private final ToolResourceLookup resources;
    private final ApprovalPort approvals;
    private final Clock clock;
    private final IdGenerator ids;
    private final Duration approvalTimeout;
    private final String tenantApproverPrincipalId;
    private final boolean approvalsEnabled;

    public ToolGuardService(ToolCatalog catalog, ToolPermissionStore permissions,
                            ToolGuardStore store, TurnLedger turns,
                            ToolResourceLookup resources, ApprovalPort approvals,
                            Clock clock, IdGenerator ids, Duration approvalTimeout,
                            String tenantApproverPrincipalId) {
        this(catalog, permissions, store, turns, resources, approvals, clock, ids,
                approvalTimeout, tenantApproverPrincipalId, true);
    }

    public ToolGuardService(ToolCatalog catalog, ToolPermissionStore permissions,
                            ToolGuardStore store, TurnLedger turns,
                            ToolResourceLookup resources, ApprovalPort approvals,
                            Clock clock, IdGenerator ids, Duration approvalTimeout,
                            String tenantApproverPrincipalId, boolean approvalsEnabled) {
        if (approvalTimeout == null || approvalTimeout.isZero() || approvalTimeout.isNegative()) {
            throw new IllegalArgumentException("approvalTimeout 必须大于 0");
        }
        this.catalog = catalog;
        this.permissions = permissions;
        this.store = store;
        this.turns = turns;
        this.resources = resources;
        this.approvals = approvals;
        this.clock = clock;
        this.ids = ids;
        this.approvalTimeout = approvalTimeout;
        this.tenantApproverPrincipalId = tenantApproverPrincipalId;
        this.approvalsEnabled = approvalsEnabled;
    }

    @Override
    public ToolDecision authorize(ToolRequest request) {
        ToolActor actor = request.actor();
        Optional<ActiveTurn> active = turns.current(request.sessionId());
        // 没有在途 turn 时也要落审计；把 session 放进占位 turnId，
        // 避免不同会话的 toolCallId 在唯一键 (turn_id, tool_call_id) 上相撞。
        String turnId = active.map(ActiveTurn::turnId)
                .orElse("none:" + request.sessionId());

        Optional<ToolAuthorization> existing = store.findByToolCall(turnId, request.toolCallId());
        if (existing.isPresent()) {
            ToolAuthorization recorded = existing.get();
            if (!sameRequest(recorded, request)) {
                throw new ToolGuardException("E_CONFLICT");
            }
            return decisionOf(recorded);
        }

        if (active.isEmpty()) {
            return deny(request, turnId, "E_NO_ACTIVE_TURN");
        }

        Optional<ToolDefinition> found = catalog.find(request.tool());
        if (found.isEmpty()) {
            return deny(request, turnId, "E_TOOL_UNKNOWN");
        }
        ToolDefinition definition = found.get();
        if (!definition.enabled()) {
            return deny(request, turnId, "E_TOOL_DISABLED");
        }
        if (!permissions.hasActiveRole(actor.tenantId(), actor.principalId())) {
            return deny(request, turnId, "E_ROLE_INACTIVE");
        }
        Optional<ToolGrant> grant = permissions.findGrant(
                actor.tenantId(), actor.principalId(), request.tool());
        if (grant.isEmpty()) {
            return deny(request, turnId, "E_TOOL_NOT_GRANTED");
        }
        if (definition.risk().exceeds(grant.get().maxRisk())) {
            return deny(request, turnId, "E_RISK_EXCEEDED");
        }

        return switch (definition.scope()) {
            case SELF -> authorizeSelf(request, definition, turnId);
            case CROSS_PRINCIPAL -> authorizeCross(request, definition, turnId);
            case EXTERNAL -> authorizeExternal(request, definition, turnId);
        };
    }

    public ApprovalView approvalStatus(String approvalId, ToolActor actor, String sessionId) {
        ToolApproval approval = store.findApproval(approvalId)
                .orElseThrow(() -> new ToolGuardException("E_NOT_FOUND"));
        ToolAuthorization authorization = store.find(approval.authorizationId())
                .orElseThrow(() -> new ToolGuardException("E_NOT_FOUND"));
        if (!authorization.actor().equals(actor)
                || !authorization.sessionId().equals(sessionId)) {
            throw new ToolGuardException("E_NOT_FOUND");
        }
        ToolApproval current = expireIfNeeded(approval);
        return new ApprovalView(current.state().name().toLowerCase(Locale.ROOT),
                current.authorizationId());
    }

    public ToolApproval decideApproval(String approvalId, String approverPrincipalId,
                                       boolean approved) {
        ToolApproval approval = store.findApproval(approvalId)
                .orElseThrow(() -> new ToolGuardException("E_NOT_FOUND"));
        if (approved && approverPrincipalId.equals(approval.requesterPrincipalId())) {
            throw new ToolGuardException("E_SELF_APPROVAL");
        }
        if (!approverPrincipalId.equals(approval.approverPrincipalId())) {
            throw new ToolGuardException("E_NOT_APPROVER");
        }
        ToolApproval current = expireIfNeeded(approval);
        if (current.state() != ApprovalState.PENDING) {
            throw new ToolGuardException("E_NOT_PENDING");
        }
        try {
            ToolApproval decided =
                    store.decideApproval(approvalId, approverPrincipalId, approved, clock.now());
            if (decided.state() != ApprovalState.APPROVED
                    && decided.state() != ApprovalState.DENIED) {
                // 读状态与写入之间过期：统一按 not pending 拒绝，不把 EXPIRED 当决策结果返回。
                throw new ToolGuardException("E_NOT_PENDING");
            }
            return decided;
        } catch (IllegalStateException race) {
            // 读状态与写入之间被另一决策抢先：按 not pending 收口，而不是 503。
            throw new ToolGuardException("E_NOT_PENDING", race);
        }
    }

    public DispatchResult dispatched(ToolActor caller, String sessionId, String authorizationId,
                                     String toolCallId) {
        ToolAuthorization authorization = store.find(authorizationId)
                .orElseThrow(() -> new ToolGuardException("E_NOT_FOUND"));
        // 派发也必须落在 token 绑定的同一 identity/session 上，不能只凭猜到的 id。
        if (!authorization.actor().equals(caller)
                || !authorization.sessionId().equals(sessionId)) {
            throw new ToolGuardException("E_NOT_FOUND");
        }
        if (!authorization.toolCallId().equals(toolCallId)) {
            throw new ToolGuardException("E_CONFLICT");
        }
        Optional<ActiveTurn> active = turns.current(authorization.sessionId());
        if (active.isEmpty() || !active.get().turnId().equals(authorization.turnId())) {
            throw new ToolGuardException("E_NO_ACTIVE_TURN");
        }
        if (store.isDispatched(authorizationId)) {
            throw new ToolGuardException("E_ALREADY_DISPATCHED");
        }
        if (authorization.decision() == ToolDecision.Outcome.DENY) {
            throw new ToolGuardException("E_DENIED");
        }
        if (authorization.decision() == ToolDecision.Outcome.ASK) {
            ToolApproval approval = store.findApproval(authorization.approvalId())
                    .orElseThrow(() -> new ToolGuardException("E_NOT_FOUND"));
            if (approval.consumedAt() != null || approval.state() != ApprovalState.APPROVED) {
                throw new ToolGuardException("E_NOT_APPROVED");
            }
        }
        try {
            store.markDispatched(authorizationId, clock.now());
        } catch (RuntimeException failure) {
            try {
                if (store.isDispatched(authorizationId)) {
                    throw new ToolGuardException("E_ALREADY_DISPATCHED", failure);
                }
            } catch (ToolGuardException already) {
                throw already;
            } catch (RuntimeException lookupFailure) {
                failure.addSuppressed(lookupFailure);
            }
            throw failure;
        }
        return new DispatchResult(true);
    }

    private ToolDecision authorizeSelf(ToolRequest request, ToolDefinition definition,
                                       String turnId) {
        if (request.resource() != null) {
            return deny(request, turnId, "E_SELF_WITH_RESOURCE");
        }
        if (definition.requiresPath()
                && (request.path() == null || request.path().isBlank())) {
            return deny(request, turnId, "E_PATH_REQUIRED");
        }
        // requiresPath=false 的工具（glob/grep）路径可选；一旦显式给了 path，仍然做
        // workspace 预检，避免用 /etc 这类宿主路径绕过文件边界。
        if (request.path() != null && !request.path().isBlank()
                && WorkspacePathPolicy.resolveWithin(request.workspaceRoot(), request.path())
                        .isEmpty()) {
            return deny(request, turnId, "E_PATH_ESCAPE");
        }
        return record(request, turnId, definition, ToolDecision.Outcome.ALLOW, null, null, null);
    }

    private ToolDecision authorizeCross(ToolRequest request, ToolDefinition definition,
                                        String turnId) {
        ResourceRef resource = request.resource();
        if (resource == null || resource.ownerPrincipalId() == null
                || resource.ownerPrincipalId().equals(request.actor().principalId())
                || resource.kind() == ResourceKind.TENANT) {
            return deny(request, turnId, "E_RESOURCE_INVALID");
        }
        if (!resources.existsOwnedBy(resource, request.actor().tenantId())) {
            return deny(request, turnId, "E_RESOURCE_INVALID");
        }
        if (request.path() != null && !request.path().isBlank()) {
            return deny(request, turnId, "E_UNEXPECTED_PATH");
        }
        if (!approvalsEnabled) {
            return deny(request, turnId, "E_APPROVAL_NOT_ENABLED");
        }
        return ask(request, definition, turnId, resource.ownerPrincipalId(),
                resource.ownerPrincipalId());
    }

    private ToolDecision authorizeExternal(ToolRequest request, ToolDefinition definition,
                                           String turnId) {
        if (!approvalsEnabled) {
            return deny(request, turnId, "E_APPROVAL_NOT_ENABLED");
        }
        if (tenantApproverPrincipalId == null || tenantApproverPrincipalId.isBlank()) {
            return deny(request, turnId, "E_NO_APPROVER");
        }
        if (tenantApproverPrincipalId.equals(request.actor().principalId())) {
            return deny(request, turnId, "E_NO_APPROVER");
        }
        String owner = request.resource() == null ? null : request.resource().ownerPrincipalId();
        return ask(request, definition, turnId, owner, tenantApproverPrincipalId);
    }

    private ToolDecision ask(ToolRequest request, ToolDefinition definition, String turnId,
                             String resourceOwner, String approver) {
        Instant now = clock.now();
        String authorizationId = ids.next("ta_");
        String approvalId = ids.next("ap_");
        ToolApprovalDraft approval = new ToolApprovalDraft(
                approvalId, authorizationId, request.actor().principalId(), resourceOwner,
                approver, now.plus(approvalTimeout), now);
        ToolDecision decision = recordWithId(authorizationId, request, turnId, definition,
                ToolDecision.Outcome.ASK, null, approvalId, approval);
        // 并发重试可能回读到另一线程已写入的 approval；只通知本次真正写入的那一条。
        if (decision.outcome() == ToolDecision.Outcome.ASK
                && approvalId.equals(decision.approvalId())) {
            try {
                approvals.notifyPending(approval.toPending());
            } catch (RuntimeException failure) {
                log.warn("approval notification failed: {}", failure.getMessage());
            }
        }
        return decision;
    }

    /** 审计只落 workspace 内的相对路径；越界绝对路径/`..` 逃逸落 null，避免记录 host 路径。 */
    private static String auditPath(ToolRequest request) {
        String path = request.path();
        if (path == null || path.isBlank()) {
            return null;
        }
        try {
            Path relative = Path.of(path);
            if (relative.isAbsolute()) {
                return null;
            }
            Path root = request.workspaceRoot().toAbsolutePath().normalize();
            Path resolved = root.resolve(relative).normalize();
            return resolved.equals(root) || !resolved.startsWith(root) ? null : path;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private ToolDecision deny(ToolRequest request, String turnId, String reason) {
        ToolDefinition definition = catalog.find(request.tool()).orElse(null);
        return record(request, turnId, definition, ToolDecision.Outcome.DENY, reason, null, null);
    }

    private ToolDecision record(ToolRequest request, String turnId, ToolDefinition definition,
                                ToolDecision.Outcome outcome, String reason,
                                String approvalId, ToolApprovalDraft approval) {
        return recordWithId(ids.next("ta_"), request, turnId, definition, outcome, reason,
                approvalId, approval);
    }

    private ToolDecision recordWithId(String authorizationId, ToolRequest request, String turnId,
                                      ToolDefinition definition, ToolDecision.Outcome outcome,
                                      String reason, String approvalId,
                                      ToolApprovalDraft approval) {
        Instant now = clock.now();
        ToolAuthorizationDraft draft = new ToolAuthorizationDraft(
                authorizationId, request.actor(), request.sessionId(), turnId,
                request.toolCallId(), request.tool(),
                definition == null ? null : definition.scope(),
                definition == null ? null : definition.risk(),
                auditPath(request), request.argsDigest(), request.resource(),
                outcome, reason, approvalId, now);
        try {
            ToolAuthorization written = store.record(draft, approval);
            return switch (outcome) {
                case ALLOW -> ToolDecision.allow(written.id());
                case DENY -> ToolDecision.deny(reason);
                case ASK -> ToolDecision.ask(written.id(), approvalId);
            };
        } catch (RuntimeException failure) {
            // 幂等检查与写入之间可能有并发重试：唯一键冲突时回读已存在的事实，
            // 不能让重试方拿到与首次不同的 deny。
            ToolDecision recovered = recoverConcurrentRecord(request, turnId, failure);
            if (recovered != null) {
                return recovered;
            }
            log.error("tool guard audit failed: {}", failure.getMessage());
            return ToolDecision.deny("E_AUDIT_UNAVAILABLE");
        }
    }

    private ToolDecision recoverConcurrentRecord(ToolRequest request, String turnId,
                                                 RuntimeException failure) {
        try {
            Optional<ToolAuthorization> existing =
                    store.findByToolCall(turnId, request.toolCallId());
            if (existing.isPresent()) {
                ToolAuthorization recorded = existing.get();
                if (!sameRequest(recorded, request)) {
                    throw new ToolGuardException("E_CONFLICT", failure);
                }
                return decisionOf(recorded);
            }
        } catch (ToolGuardException conflict) {
            throw conflict;
        } catch (RuntimeException lookupFailure) {
            failure.addSuppressed(lookupFailure);
        }
        return null;
    }

    private ToolApproval expireIfNeeded(ToolApproval approval) {
        if (approval.state() == ApprovalState.PENDING
                && !clock.now().isBefore(approval.expiresAt())) {
            return store.expireApproval(approval.id(), clock.now());
        }
        return approval;
    }

    private static boolean sameRequest(ToolAuthorization recorded, ToolRequest request) {
        return recorded.actor().equals(request.actor())
                && recorded.sessionId().equals(request.sessionId())
                && recorded.tool().equals(request.tool())
                && java.util.Objects.equals(recorded.path(), request.path())
                && java.util.Objects.equals(recorded.argsDigest(), request.argsDigest())
                && java.util.Objects.equals(recorded.resource(), request.resource());
    }

    private static ToolDecision decisionOf(ToolAuthorization recorded) {
        return switch (recorded.decision()) {
            case ALLOW -> ToolDecision.allow(recorded.id());
            case DENY -> ToolDecision.deny(recorded.reason());
            case ASK -> ToolDecision.ask(recorded.id(), recorded.approvalId());
        };
    }

    public record ApprovalView(String state, String authorizationId) {
    }

    public record DispatchResult(boolean dispatched) {
    }
}
