package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.grandtheory.moss.application.toolguard.ApprovalPort;
import io.github.grandtheory.moss.application.toolguard.ResourceKind;
import io.github.grandtheory.moss.application.toolguard.ResourceRef;
import io.github.grandtheory.moss.application.toolguard.ToolActor;
import io.github.grandtheory.moss.application.toolguard.ToolApproval;
import io.github.grandtheory.moss.application.toolguard.ToolApprovalDraft;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorization;
import io.github.grandtheory.moss.application.toolguard.ToolAuthorizationDraft;
import io.github.grandtheory.moss.application.toolguard.ToolDecision;
import io.github.grandtheory.moss.application.toolguard.ToolDefinition;
import io.github.grandtheory.moss.application.toolguard.ToolGuardException;
import io.github.grandtheory.moss.application.toolguard.ToolGuardService;
import io.github.grandtheory.moss.application.toolguard.ToolGuardStore;
import io.github.grandtheory.moss.application.toolguard.ToolRequest;
import io.github.grandtheory.moss.application.toolguard.ToolRisk;
import io.github.grandtheory.moss.application.toolguard.ToolScope;
import io.github.grandtheory.moss.harness.memory.InMemoryToolGuardStore;
import io.github.grandtheory.moss.harness.memory.InMemoryToolPermissionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTurnLedger;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

/** T1–T5/T8：平台授权、路径、跨 Principal/外部审批与 turn 绑定。 */
class ToolGuardServiceTest {

    @TempDir
    Path tempDir;

    private final ToolActor actor = new ToolActor("t_default", "p_a", "ws_a", "main@p_a");
    private final InMemoryToolPermissionStore permissions = new InMemoryToolPermissionStore();
    private final InMemoryToolGuardStore store = new InMemoryToolGuardStore();
    private final InMemoryTurnLedger turns = new InMemoryTurnLedger();
    private final FixedClock clock = new FixedClock(Instant.parse("2026-12-02T00:00:00Z"));
    private final SequentialIdGenerator ids = new SequentialIdGenerator();
    private final CountingApprovalPort approvals = new CountingApprovalPort();
    private final AtomicInteger callSeq = new AtomicInteger();
    private Path workspace;

    @BeforeEach
    void setUp() throws Exception {
        workspace = tempDir.resolve("workspace");
        Files.createDirectories(workspace.resolve("sub"));
        Files.writeString(workspace.resolve("a.txt"), "hello");
        Files.writeString(tempDir.resolve("outside.txt"), "outside");
        Files.createSymbolicLink(workspace.resolve("link"), tempDir.resolve("outside.txt"));
        permissions.grantRole("t_default", "p_a", "member");
        permissions.grantTool("t_default", "p_a", "read", ToolRisk.READ);
        permissions.grantTool("t_default", "p_a", "write", ToolRisk.WRITE);
        permissions.grantTool("t_default", "p_a", "bash", ToolRisk.IRREVERSIBLE);
        permissions.grantTool("t_default", "p_a", "cross.session.read", ToolRisk.INTERNAL);
        permissions.grantTool("t_default", "p_a", "external.mail", ToolRisk.EXTERNAL);
        turns.begin("s_a", "t_1");
    }

    @Test
    void platformAuthorizationMatrix() {
        assertThat(authorize("read", "a.txt", null).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);

        permissions.revokeTool("t_default", "p_a", "read");
        assertThat(authorize("read", "a.txt", null).reason()).isEqualTo("E_TOOL_NOT_GRANTED");

        permissions.revokeRoles("t_default", "p_a");
        assertThat(authorize("write", "a.txt", null).reason()).isEqualTo("E_ROLE_INACTIVE");

        permissions.grantRole("t_default", "p_a", "member");
        permissions.grantTool("t_default", "p_a", "write", ToolRisk.READ);
        assertThat(authorize("write", "a.txt", null).reason()).isEqualTo("E_RISK_EXCEEDED");
        assertThat(authorize("unknown.tool", null, null).reason()).isEqualTo("E_TOOL_UNKNOWN");
        assertThat(approvals.count).hasValue(0);
    }

    @Test
    void disabledCatalogEntryDenies() {
        permissions.grantTool("t_default", "p_a", "off", ToolRisk.READ);
        ToolGuardService guarded = new ToolGuardService(
                new StaticToolCatalog(List.of(
                        new ToolDefinition("off", ToolScope.SELF, ToolRisk.READ, false, false))),
                permissions, store, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin");

        assertThat(guarded.authorize(request("off", null, null, nextCall())).reason())
                .isEqualTo("E_TOOL_DISABLED");
    }

    @Test
    void pathEscapeMatrixAndSelfNeverAsks() throws Exception {
        assertThat(authorize("read", "sub/../a.txt", null).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(authorize("read", "../outside.txt", null).reason()).isEqualTo("E_PATH_ESCAPE");
        assertThat(authorize("read", "/etc/passwd", null).reason()).isEqualTo("E_PATH_ESCAPE");
        assertThat(authorize("read", "link", null).reason()).isEqualTo("E_PATH_ESCAPE");

        Path otherPrincipal = tempDir.resolve("principals/p_b/workspace/a.txt");
        Files.createDirectories(otherPrincipal.getParent());
        assertThat(authorize("read", otherPrincipal.toString(), null).reason())
                .isEqualTo("E_PATH_ESCAPE");
        assertThat(approvals.count).hasValue(0);
    }

    @Test
    void optionalPathIsStillCheckedWhenProvided() {
        permissions.grantTool("t_default", "p_a", "glob", ToolRisk.READ);
        permissions.grantTool("t_default", "p_a", "grep", ToolRisk.READ);
        ToolGuardService baseline = new ToolGuardService(StaticToolCatalog.baseline(),
                permissions, store, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin", false);

        assertThat(baseline.authorize(request("glob", null, null, nextCall())).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(baseline.authorize(request("glob", "src", null, nextCall())).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(baseline.authorize(request("glob", "/etc", null, nextCall())).reason())
                .isEqualTo("E_PATH_ESCAPE");
        assertThat(baseline.authorize(request("grep", "../outside", null, nextCall())).reason())
                .isEqualTo("E_PATH_ESCAPE");
    }

    @Test
    void officeInputPathPolicy() {
        permissions.grantTool("t_default", "p_a", "office_convert", ToolRisk.WRITE);
        ToolGuardService baseline = new ToolGuardService(StaticToolCatalog.baseline(),
                permissions, store, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin", false);

        assertThat(baseline.authorize(request("office_convert", "sub/a.docx", null, nextCall()))
                .outcome()).isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(baseline.authorize(request("office_convert", "../outside.docx", null, nextCall()))
                .reason()).isEqualTo("E_PATH_ESCAPE");
        assertThat(baseline.authorize(request("office_convert", "/tmp/outside.docx", null, nextCall()))
                .reason()).isEqualTo("E_PATH_ESCAPE");
        assertThat(approvals.count).hasValue(0);
    }

    @Test
    void crossPrincipalApprovalLifecycle() {
        ResourceRef resource = new ResourceRef("p_b", ResourceKind.SESSION, "s_b");
        String callId = nextCall();
        ToolDecision asked = authorize("cross.session.read", null, resource, callId);
        assertThat(asked.outcome()).isEqualTo(ToolDecision.Outcome.ASK);
        assertThat(service().approvalStatus(asked.approvalId(), actor, "s_a").state())
                .isEqualTo("pending");
        assertThatThrownBy(() -> service().approvalStatus(asked.approvalId(), actor, "s_b"))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NOT_FOUND");

        assertThatThrownBy(() -> service().decideApproval(asked.approvalId(), "p_a", true))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_SELF_APPROVAL");
        assertThat(service().decideApproval(asked.approvalId(), "p_b", true).state().name())
                .isEqualTo("APPROVED");
        assertThat(service().dispatched(actor, "s_a", asked.authorizationId(), callId)
                .dispatched()).isTrue();
        assertThatThrownBy(() -> service().dispatched(actor, "s_a", asked.authorizationId(), callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_ALREADY_DISPATCHED");

        ToolDecision again = authorize("cross.session.read", null, resource);
        assertThat(again.outcome()).isEqualTo(ToolDecision.Outcome.ASK);
        assertThat(again.approvalId()).isNotEqualTo(asked.approvalId());

        clock.advance(Duration.ofMinutes(6));
        assertThat(service().approvalStatus(again.approvalId(), actor, "s_a").state())
                .isEqualTo("expired");
        assertThatThrownBy(() ->
                service().decideApproval(again.approvalId(), "p_b", true))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NOT_PENDING");
    }

    @Test
    void externalApprovalRoutesAndRejectsMissingApprover() {
        String callId = nextCall();
        ToolDecision asked = authorize("external.mail", null, null, callId);
        assertThat(asked.outcome()).isEqualTo(ToolDecision.Outcome.ASK);
        assertThatThrownBy(() -> service().decideApproval(asked.approvalId(), "p_a", true))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_SELF_APPROVAL");
        assertThat(service().decideApproval(asked.approvalId(), "p_admin", true).state().name())
                .isEqualTo("APPROVED");
        assertThat(service().dispatched(actor, "s_a", asked.authorizationId(), callId)
                .dispatched()).isTrue();

        assertThat(authorizeWithApprover("", "external.mail", null).reason())
                .isEqualTo("E_NO_APPROVER");
        assertThat(authorizeWithApprover("p_a", "external.mail", null).reason())
                .isEqualTo("E_NO_APPROVER");
    }

    @Test
    void approvalExpiresAndCannotBeReused() {
        String callId = nextCall();
        ToolDecision asked = authorize("external.mail", null, null, callId);
        clock.advance(Duration.ofMinutes(6));
        assertThat(service().approvalStatus(asked.approvalId(), actor, "s_a").state())
                .isEqualTo("expired");
        assertThatThrownBy(() -> service().dispatched(actor, "s_a", asked.authorizationId(), callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NOT_APPROVED");
    }

    @Test
    void turnBindingAndIdempotency() {
        String callId = nextCall();
        turns.end("s_a", "t_1");
        assertThat(authorize("read", "a.txt", null, callId).reason())
                .isEqualTo("E_NO_ACTIVE_TURN");

        turns.begin("s_a", "t_2");
        ToolDecision first = authorize("read", "a.txt", null, callId);
        assertThat(first.outcome()).isEqualTo(ToolDecision.Outcome.ALLOW);
        ToolDecision retry = authorize("read", "a.txt", null, callId);
        assertThat(retry.authorizationId()).isEqualTo(first.authorizationId());
        assertThatThrownBy(() -> authorize("read", "sub/a.txt", null, callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_CONFLICT");

        turns.end("s_a", "t_2");
        assertThatThrownBy(() ->
                service().dispatched(actor, "s_a", first.authorizationId(), callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NO_ACTIVE_TURN");
    }

    @Test
    void auditFailureDenies() {
        ToolGuardStore failing = new InMemoryToolGuardStore() {
            @Override
            public ToolAuthorization record(ToolAuthorizationDraft draft,
                                            ToolApprovalDraft approvalOrNull) {
                throw new IllegalStateException("db down");
            }
        };
        ToolGuardService broken = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, failing, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin");
        assertThat(broken.authorize(request("read", "a.txt", null, nextCall())).reason())
                .isEqualTo("E_AUDIT_UNAVAILABLE");
    }

    @Test
    void denialAndIdentityChecksBlockDispatch() {
        ResourceRef resource = new ResourceRef("p_b", ResourceKind.SESSION, "s_b");
        String callId = nextCall();
        ToolDecision asked = authorize("cross.session.read", null, resource, callId);
        assertThat(service().decideApproval(asked.approvalId(), "p_b", false).state().name())
                .isEqualTo("DENIED");

        assertThatThrownBy(() -> service().dispatched(actor, "s_a", asked.authorizationId(), callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NOT_APPROVED");
        assertThatThrownBy(() -> service().dispatched(actor, "s_a", asked.authorizationId(), "other"))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_CONFLICT");
        ToolActor other = new ToolActor("t_default", "p_c", "ws_a", "main@p_c");
        assertThatThrownBy(() -> service().dispatched(other, "s_a", asked.authorizationId(), callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NOT_FOUND");
    }

    @Test
    void noTurnDeniesDoNotCollideAcrossSessions() {
        turns.end("s_a", "t_1");
        ToolActor other = new ToolActor("t_default", "p_b", "ws_b", "main@p_b");

        assertThat(service().authorize(request("read", "a.txt", null, "call_x")).reason())
                .isEqualTo("E_NO_ACTIVE_TURN");
        assertThat(service().authorize(new ToolRequest(
                other, workspace, "s_b", "call_x", "read", "a.txt", null, null)).reason())
                .isEqualTo("E_NO_ACTIVE_TURN");
    }

    @Test
    void concurrentDuplicateRecoversExistingDecision() {
        RacingStore racing = new RacingStore();
        racing.seed(new ToolAuthorizationDraft(
                "ta_seed", actor, "s_a", "t_1", "call_race", "read",
                ToolScope.SELF, ToolRisk.READ, "a.txt", "sha256:abc", null,
                ToolDecision.Outcome.ALLOW, null, null,
                Instant.parse("2026-12-02T00:00:00Z")));
        ToolGuardService service = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, racing, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin");

        ToolDecision decision = service.authorize(
                new ToolRequest(actor, workspace, "s_a", "call_race", "read", "a.txt",
                        "sha256:abc", null));

        assertThat(decision.outcome()).isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(decision.authorizationId()).isEqualTo("ta_seed");
    }

    @Test
    void concurrentAskDoesNotNotifyPhantomApproval() {
        RacingStore racing = new RacingStore();
        ResourceRef resource = new ResourceRef("p_b", ResourceKind.SESSION, "s_b");
        Instant now = Instant.parse("2026-12-02T00:00:00Z");
        racing.seed(new ToolAuthorizationDraft(
                        "ta_seed_ask", actor, "s_a", "t_1", "call_ask", "cross.session.read",
                        ToolScope.CROSS_PRINCIPAL, ToolRisk.INTERNAL, null, "sha256:abc",
                        resource, ToolDecision.Outcome.ASK, null, "ap_seed", now),
                new ToolApprovalDraft("ap_seed", "ta_seed_ask", "p_a", "p_b", "p_b",
                        now.plusSeconds(300), now));
        ToolGuardService service = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, racing, turns, (r, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin");

        ToolDecision decision = service.authorize(new ToolRequest(
                actor, workspace, "s_a", "call_ask", "cross.session.read", null,
                "sha256:abc", resource));

        assertThat(decision.outcome()).isEqualTo(ToolDecision.Outcome.ASK);
        assertThat(decision.approvalId()).isEqualTo("ap_seed");
        assertThat(approvals.count).hasValue(0);
    }

    @Test
    void approvalNotificationFailureDoesNotRollbackAsk() {
        ApprovalPort failing = approval -> {
            throw new IllegalStateException("notifier down");
        };
        ToolGuardService service = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, store, turns, (resource, tenant) -> true, failing,
                clock, ids, Duration.ofMinutes(5), "p_admin");

        String callId = nextCall();
        ToolDecision decision = service.authorize(
                request("external.mail", null, null, callId));

        assertThat(decision.outcome()).isEqualTo(ToolDecision.Outcome.ASK);
        assertThat(service.approvalStatus(decision.approvalId(), actor, "s_a").state())
                .isEqualTo("pending");

        clock.advance(Duration.ofMinutes(6));
        assertThat(service.approvalStatus(decision.approvalId(), actor, "s_a").state())
                .isEqualTo("expired");
        assertThatThrownBy(() -> service.dispatched(
                actor, "s_a", decision.authorizationId(), callId))
                .isInstanceOf(ToolGuardException.class)
                .hasMessage("E_NOT_APPROVED");
    }

    @Test
    void baselineCatalogCoversActualDshTools() {
        permissions.grantTool("t_default", "p_a", "web_fetch", ToolRisk.EXTERNAL);
        ToolGuardService baseline = new ToolGuardService(StaticToolCatalog.baseline(),
                permissions, store, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin", false);

        assertThat(baseline.authorize(request("read", "a.txt", null, nextCall())).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(baseline.authorize(request("write", "a.txt", null, nextCall())).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(baseline.authorize(request("bash", null, null, nextCall())).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);
        assertThat(baseline.authorize(request("web_fetch", null, null, nextCall())).outcome())
                .isEqualTo(ToolDecision.Outcome.ALLOW);

        permissions.grantTool("t_default", "p_a", "web_fetch", ToolRisk.WRITE);
        assertThat(baseline.authorize(request("web_fetch", null, null, nextCall())).reason())
                .isEqualTo("E_RISK_EXCEEDED");
    }

    @Test
    void approvalsDisabledTurnsAskIntoDeny() {
        ToolGuardService closed = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, store, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "p_admin", false);

        String crossCall = nextCall();
        ToolDecision cross = closed.authorize(new ToolRequest(
                actor, workspace, "s_a", crossCall, "cross.session.read", null,
                "sha256:abc", new ResourceRef("p_b", ResourceKind.SESSION, "s_b")));
        assertThat(cross.outcome()).isEqualTo(ToolDecision.Outcome.DENY);
        assertThat(cross.reason()).isEqualTo("E_APPROVAL_NOT_ENABLED");
        assertThat(cross.approvalId()).isNull();
        ToolAuthorization crossRow = store.findByToolCall("t_1", crossCall).orElseThrow();
        assertThat(crossRow.decision()).isEqualTo(ToolDecision.Outcome.DENY);
        assertThat(crossRow.reason()).isEqualTo("E_APPROVAL_NOT_ENABLED");
        assertThat(crossRow.approvalId()).isNull();

        String externalCall = nextCall();
        ToolDecision external = closed.authorize(new ToolRequest(
                actor, workspace, "s_a", externalCall, "external.mail", null,
                "sha256:abc", null));
        assertThat(external.outcome()).isEqualTo(ToolDecision.Outcome.DENY);
        assertThat(external.reason()).isEqualTo("E_APPROVAL_NOT_ENABLED");
        ToolAuthorization externalRow = store.findByToolCall("t_1", externalCall).orElseThrow();
        assertThat(externalRow.decision()).isEqualTo(ToolDecision.Outcome.DENY);
        assertThat(externalRow.reason()).isEqualTo("E_APPROVAL_NOT_ENABLED");
        assertThat(approvals.count).hasValue(0);

        ToolGuardService noApprover = new ToolGuardService(StaticToolCatalog.defaults(),
                permissions, store, turns, (resource, tenant) -> true, approvals,
                clock, ids, Duration.ofMinutes(5), "", false);
        assertThat(noApprover.authorize(new ToolRequest(
                actor, workspace, "s_a", nextCall(), "external.mail", null,
                "sha256:abc", null)).reason()).isEqualTo("E_APPROVAL_NOT_ENABLED");
    }

    @Test
    void selfDoesNotNotifyAndCrossNotifies() {
        authorize("read", "a.txt", null);
        assertThat(approvals.count).hasValue(0);
        authorize("cross.session.read", null, new ResourceRef("p_b", ResourceKind.SESSION, "s_b"));
        assertThat(approvals.count).hasValue(1);
    }

    private String nextCall() {
        return "call_" + callSeq.incrementAndGet();
    }

    private ToolDecision authorize(String tool, String path, ResourceRef resource) {
        return authorize(tool, path, resource, nextCall());
    }

    private ToolDecision authorize(String tool, String path, ResourceRef resource, String callId) {
        return service().authorize(request(tool, path, resource, callId));
    }

    private ToolDecision authorizeWithApprover(String approver, String tool, String path) {
        return service(approver).authorize(request(tool, path, null, nextCall()));
    }

    private ToolRequest request(String tool, String path, ResourceRef resource, String callId) {
        return new ToolRequest(actor, workspace, "s_a", callId, tool, path,
                "sha256:abc", resource);
    }

    private ToolGuardService service() {
        return service("p_admin");
    }

    private ToolGuardService service(String approver) {
        return new ToolGuardService(StaticToolCatalog.defaults(), permissions, store, turns,
                (resource, tenant) -> true, approvals, clock, ids,
                Duration.ofMinutes(5), approver);
    }

    /** 模拟“幂等检查时还没写入、插入时已被另一线程写入”的竞态。 */
    private static final class RacingStore extends InMemoryToolGuardStore {
        private int lookups;
        private boolean inserted;

        void seed(ToolAuthorizationDraft draft) {
            super.record(draft, null);
        }

        void seed(ToolAuthorizationDraft draft, ToolApprovalDraft approval) {
            super.record(draft, approval);
        }

        @Override
        public synchronized java.util.Optional<ToolAuthorization> findByToolCall(
                String turnId, String toolCallId) {
            lookups++;
            return lookups == 1
                    ? java.util.Optional.empty()
                    : super.findByToolCall(turnId, toolCallId);
        }

        @Override
        public synchronized ToolAuthorization record(ToolAuthorizationDraft draft,
                                                    ToolApprovalDraft approvalOrNull) {
            if (!inserted) {
                inserted = true;
                throw new IllegalStateException("duplicate authorization");
            }
            return super.record(draft, approvalOrNull);
        }
    }

    private static final class CountingApprovalPort implements ApprovalPort {
        private final AtomicInteger count = new AtomicInteger();

        @Override
        public void notifyPending(ToolApproval approval) {
            count.incrementAndGet();
        }
    }
}
