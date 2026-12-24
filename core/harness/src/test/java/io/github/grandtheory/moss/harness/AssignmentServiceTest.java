package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.AssignmentException;
import io.github.grandtheory.moss.application.AssignmentService;
import io.github.grandtheory.moss.harness.memory.InMemoryAgentCatalog;
import io.github.grandtheory.moss.harness.memory.InMemoryAssignmentStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryPrincipalStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTenantStore;
import io.github.grandtheory.moss.harness.memory.InMemoryWorkspaceStore;
import io.github.grandtheory.moss.domain.Agent;
import io.github.grandtheory.moss.domain.AgentKind;
import io.github.grandtheory.moss.domain.AgentStatus;
import io.github.grandtheory.moss.domain.Assignment;
import io.github.grandtheory.moss.domain.AssignmentMode;
import io.github.grandtheory.moss.domain.AssignmentReportKind;
import io.github.grandtheory.moss.domain.AssignmentStage;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalIdentity;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Tenant;
import io.github.grandtheory.moss.domain.TenantStatus;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.domain.WorkspaceStatus;

class AssignmentServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-24T00:00:00Z");

    private final InMemoryTenantStore tenants = new InMemoryTenantStore();
    private final InMemoryPrincipalStore principals = new InMemoryPrincipalStore();
    private final InMemoryWorkspaceStore workspaces = new InMemoryWorkspaceStore();
    private final InMemoryAgentCatalog agents = new InMemoryAgentCatalog();
    private final InMemoryTaskStore tasks = new InMemoryTaskStore();
    private final InMemorySessionStore sessions = new InMemorySessionStore();
    private final InMemoryAssignmentStore assignments = new InMemoryAssignmentStore(sessions);
    private final InMemoryAttentionStore attention = new InMemoryAttentionStore();
    private final AtomicInteger ids = new AtomicInteger();
    private final AssignmentService service;

    AssignmentServiceTest() {
        Instant clockNow = NOW;
        service = new AssignmentService(assignments, sessions, attention, () -> clockNow,
                prefix -> prefix + ids.incrementAndGet());
    }

    private void seed() {
        String tenantId = "t_1";
        tenants.ensure(new Tenant(tenantId, "Test", TenantStatus.ACTIVE));
        Principal principal = new Principal("p_1", tenantId, PrincipalKind.HUMAN, null,
                "Test", 30001, PrincipalStatus.ACTIVE);
        principals.saveHumanWithIdentity(principal,
                new PrincipalIdentity(tenantId, "p_1", "cli", "acct_1"));
        workspaces.save(new Workspace("ws_1", tenantId, "p_1",
                Workspace.relativePathFor(tenantId, "p_1"), WorkspaceStatus.ACTIVE));
        agents.save(new Agent("main@p_1", tenantId, "p_1", AgentKind.MAIN, "main",
                AgentStatus.ACTIVE));
        tasks.create(new Task("t_task", tenantId, "p_1", "ws_1", "Task", null, null,
                "tasks/t_task", NOW, NOW, null));
        SessionScope scope = new SessionScope(tenantId, "p_1", "ws_1", "main@p_1");
        sessions.adoptRoot(new Session("s_main", scope, SessionStatus.ACTIVE, NOW,
                SessionRole.MAIN, null, null, null));
        sessions.adoptWorker(new Session("s_worker", scope, SessionStatus.ACTIVE, NOW,
                SessionRole.WORKER, "t_task", "s_main", "worker"));
        sessions.adoptWorker(new Session("s_worker_2", scope, SessionStatus.ACTIVE, NOW,
                SessionRole.WORKER, "t_task", "s_main", "worker2"));
    }

    private AssignmentService.CreateResult create(String requestId, String target) {
        return service.create("t_1", "p_1", "ws_1", "s_main", target, requestId,
                AssignmentMode.CONTINUE, "title", "msg_" + requestId, "server");
    }

    @Test
    void createIsIdempotentAndConflictsOnDifferentTarget() {
        seed();
        var first = create("req_1", "s_worker");
        assertThat(first.created()).isTrue();
        var duplicate = create("req_1", "s_worker");
        assertThat(duplicate.created()).isFalse();
        assertThat(duplicate.assignment().assignmentId())
                .isEqualTo(first.assignment().assignmentId());
        assertThatThrownBy(() -> create("req_1", "s_worker_2"))
                .isInstanceOf(AssignmentException.class)
                .extracting(error -> ((AssignmentException) error).code())
                .isEqualTo(AssignmentException.CONFLICT);
        assertThat(service.findByRequestId("t_1", "p_1", "req_1")).isPresent();
    }

    @Test
    void deliveryReportCancelAndStageFollowFacts() {
        seed();
        Assignment assignment = create("req_2", "s_worker").assignment();
        String id = assignment.assignmentId();
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.QUEUED);
        service.markDispatched("t_1", "p_1", id, "server", NOW.plusSeconds(60));
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.DISPATCHING);
        service.markAcked("t_1", "p_1", id);
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.RUNNING);

        var waiting = service.appendReport("t_1", "p_1", id, "msg_wait",
                AssignmentReportKind.WAITING, "等确认", "[]", "s_worker", "1");
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.WAITING_INPUT);
        assertThat(service.reports(id)).containsExactly(waiting);
        assertThat(service.appendReport("t_1", "p_1", id, "msg_wait",
                AssignmentReportKind.WAITING, "重复", "[]", "s_worker", "1").reportId())
                .isEqualTo(waiting.reportId());

        assertThatThrownBy(() -> service.appendReport("t_1", "p_1", id, "msg_bad",
                AssignmentReportKind.READY, "x", "[]", "s_main", "1"))
                .isInstanceOf(AssignmentException.class)
                .extracting(error -> ((AssignmentException) error).code())
                .isEqualTo(AssignmentException.REPORT_SESSION_MISMATCH);

        Assignment cancelled = service.cancel("t_1", "p_1", id, "user-cancel");
        assertThat(cancelled.cancelled()).isTrue();
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.CANCELLED);
        assertThat(service.cancel("t_1", "p_1", id, "again").cancelledAt())
                .isEqualTo(cancelled.cancelledAt());
    }

    @Test
    void sameSessionReportsDoNotOverwriteAndTerminalBlocksCancel() {
        seed();
        Assignment first = create("req_3", "s_worker").assignment();
        Assignment second = create("req_4", "s_worker").assignment();
        service.appendReport("t_1", "p_1", first.assignmentId(), "msg_r1",
                AssignmentReportKind.READY, "first", "[]", "s_worker", "1");
        service.appendReport("t_1", "p_1", second.assignmentId(), "msg_r2",
                AssignmentReportKind.FAILED, "second", "[]", "s_worker", "2");
        assertThat(service.reports(first.assignmentId())).hasSize(1);
        assertThat(service.reports(second.assignmentId())).hasSize(1);
        assertThat(service.stage("t_1", "p_1", first.assignmentId()))
                .isEqualTo(AssignmentStage.REPORTED);
        Assignment unchanged = service.cancel("t_1", "p_1", first.assignmentId(), "stopped");
        assertThat(unchanged.cancelled()).isFalse();
    }

    @Test
    void waitingAttentionAndReconcileProduceWaitingAndUnknown() {
        seed();
        Assignment assignment = create("req_5", "s_worker").assignment();
        String id = assignment.assignmentId();
        attention.create(new AttentionItem("att_1", "t_1", "p_1", "t_task", "s_worker",
                "moss.attention", "CLARIFICATION", AttentionState.OPEN, "ask", null,
                "null", "[]", true, null, null, NOW, NOW, null, null, id));
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.WAITING_INPUT);
        attention.transition("att_1", AttentionState.RESOLVED, "user", NOW.plusSeconds(1));
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.QUEUED);

        service.markDispatched("t_1", "p_1", id, "server", NOW.minusSeconds(1));
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.UNKNOWN);
        assertThat(service.reconcile()).isEqualTo(1);
        assertThat(service.deliveries(id)).singleElement()
                .extracting(delivery -> delivery.reconciledAt()).isNotNull();
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.UNKNOWN);
        service.markAcked("t_1", "p_1", id);
        assertThat(service.stage("t_1", "p_1", id)).isEqualTo(AssignmentStage.RUNNING);
    }
}
