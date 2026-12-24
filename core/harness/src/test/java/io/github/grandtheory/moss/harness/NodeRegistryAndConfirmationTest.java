package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.ConfirmationException;
import io.github.grandtheory.moss.application.ConfirmationService;
import io.github.grandtheory.moss.application.NodeException;
import io.github.grandtheory.moss.application.NodeHandshakeException;
import io.github.grandtheory.moss.application.NodePolicy;
import io.github.grandtheory.moss.application.NodePreferenceService;
import io.github.grandtheory.moss.application.NodeRegistryService;
import io.github.grandtheory.moss.application.audit.PortalAuditService;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.ConfirmationStore;
import io.github.grandtheory.moss.application.port.NodeBindingStore;
import io.github.grandtheory.moss.application.port.NodePairingStore;
import io.github.grandtheory.moss.application.port.NodePreferenceStore;
import io.github.grandtheory.moss.application.port.NodeStore;
import io.github.grandtheory.moss.application.port.SessionStore;
import io.github.grandtheory.moss.application.port.TaskStore;
import io.github.grandtheory.moss.domain.ConfirmationKind;
import io.github.grandtheory.moss.domain.ConfirmationProposal;
import io.github.grandtheory.moss.domain.ConfirmationStatus;
import io.github.grandtheory.moss.domain.ConfirmationTarget;
import io.github.grandtheory.moss.domain.NodeStatus;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.Session;
import io.github.grandtheory.moss.domain.SessionRole;
import io.github.grandtheory.moss.domain.SessionScope;
import io.github.grandtheory.moss.domain.SessionStatus;
import io.github.grandtheory.moss.domain.Task;
import io.github.grandtheory.moss.domain.Workspace;
import io.github.grandtheory.moss.harness.memory.InMemoryConfirmationStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodeBindingStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodePairingStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodePreferenceStore;
import io.github.grandtheory.moss.harness.memory.InMemoryNodeStore;
import io.github.grandtheory.moss.harness.memory.InMemoryPortalEventStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionStore;
import io.github.grandtheory.moss.harness.memory.InMemoryTaskStore;
import io.github.grandtheory.moss.harness.UuidIdGenerator;
import io.github.grandtheory.moss.domain.WorkspaceStatus;

class NodeRegistryAndConfirmationTest {

    private static final class MutableClock implements Clock {
        Instant now = Instant.parse("2026-12-24T00:00:00Z");
        @Override public Instant now() { return now; }
    }

    private final MutableClock clock = new MutableClock();
    private final NodeStore nodes = new InMemoryNodeStore();
    private final NodeBindingStore bindings = new InMemoryNodeBindingStore();
    private final NodePairingStore pairings = new InMemoryNodePairingStore();
    private final NodePreferenceStore preferencesStore = new InMemoryNodePreferenceStore();
    private final ConfirmationStore confirmationStore = new InMemoryConfirmationStore();
    private final TaskStore tasks = new InMemoryTaskStore();
    private final SessionStore sessions = new InMemorySessionStore();
    private final NodeConnectionHub hub = new NodeConnectionHub();
    private final UuidIdGenerator ids = new UuidIdGenerator();
    private final NodePolicy policy = NodePolicy.defaults();
    private final PortalAuditService audit = new PortalAuditService(
            new InMemoryPortalEventStore(), ids, clock);
    private final NodeRegistryService registry = new NodeRegistryService(
            nodes, bindings, pairings, hub, clock, ids, policy, audit);
    private final NodePreferenceService preferences = new NodePreferenceService(
            preferencesStore, registry, clock);
    private final ConfirmationService confirmations = new ConfirmationService(
            confirmationStore, new JacksonConfirmationCodec(), tasks, sessions,
            registry, preferences, ids, clock, policy, audit);

    private final Principal principal = new Principal(
            "p_1", "t_1", PrincipalKind.HUMAN, null, "李", 30001, PrincipalStatus.ACTIVE);
    private final Workspace workspace = new Workspace(
            "w_1", "t_1", "p_1", Workspace.relativePathFor("t_1", "p_1"),
            WorkspaceStatus.ACTIVE);

    private Session seedMain() {
        Session main = new Session("s_main",
                new SessionScope("t_1", "p_1", "w_1", "a_1"),
                SessionStatus.ACTIVE, clock.now(), SessionRole.MAIN,
                null, null, null, "server");
        sessions.adoptRoot(main);
        return main;
    }

    private NodeRegistryService.HelloAck pairNode(String name) {
        NodeRegistryService.PairingCreated code = registry.createPairingCode(principal, workspace);
        assertThat(code.code()).startsWith("MOSS-");
        return registry.authenticate(new NodeRegistryService.HelloRequest(
                "moss.node.v1", code.code(), null, null, name,
                "0.1.0", "0.2.3-alpha.3", "/Users/me/Moss", "{\"maxSlots\":1}", 0L));
    }

    @Test
    void pairingRejectsExpiredOrIncompatibleAndListsServerFirst() {
        NodeRegistryService.PairingCreated code = registry.createPairingCode(principal, workspace);
        assertThatThrownBy(() -> registry.authenticate(new NodeRegistryService.HelloRequest(
                "moss.node.v1", code.code(), null, null, "Mac",
                "0.0.1", "0.2.3-alpha.3", "/Users/me/Moss", "{}", 0L)))
                .isInstanceOf(NodeHandshakeException.class)
                .extracting("code").isEqualTo("E_VERSION_INCOMPATIBLE");
        NodeRegistryService.PairingCreated fresh = registry.createPairingCode(principal, workspace);
        assertThat(fresh.code()).isNotEqualTo(code.code());
        clock.now = clock.now.plusSeconds(16 * 60);
        assertThatThrownBy(() -> registry.authenticate(new NodeRegistryService.HelloRequest(
                "moss.node.v1", fresh.code(), null, null, "Mac",
                "0.1.0", "0.2.3-alpha.3", "/Users/me/Moss", "{}", 0L)))
                .isInstanceOf(NodeHandshakeException.class);
        assertThat(registry.listNodes("t_1", "p_1").get(0).nodeId()).isEqualTo("server");
    }

    @Test
    void statusDerivesFromConnectionAndHeartbeatWindow() {
        NodeRegistryService.HelloAck ack = pairNode("我的 Mac");
        assertThat(ack.nodeId()).matches("nd-[0-9a-f]{12}");
        assertThat(registry.statusOfNode("t_1", "p_1", ack.nodeId())).isEqualTo(NodeStatus.OFFLINE);
        io.github.grandtheory.moss.application.port.NodeTransport transport =
                new io.github.grandtheory.moss.application.port.NodeTransport() {
                    @Override public void send(Map<String, Object> frame) {}
                    @Override public void close(int code, String reason) {}
                };
        hub.attach(ack.nodeId(), transport);
        assertThat(registry.statusOfNode("t_1", "p_1", ack.nodeId())).isEqualTo(NodeStatus.ONLINE);
        NodeRegistryService.NodeRef usable = registry.requireUsable("t_1", "p_1", "我的 Mac");
        assertThat(usable.nodeId()).isEqualTo(ack.nodeId());
        assertThat(usable.mossHome()).isEqualTo("/Users/me/Moss");
        registry.revoke("t_1", "p_1", ack.nodeId());
        assertThatThrownBy(() -> registry.requireUsable("t_1", "p_1", ack.nodeId()))
                .isInstanceOf(NodeException.class)
                .extracting("code").isEqualTo("E_NODE_REVOKED");
        assertThatThrownBy(() -> registry.revoke("t_1", "p_1", "server"))
                .isInstanceOf(NodeException.class)
                .extracting("code").isEqualTo("E_NODE_BUILTIN");
    }

    @Test
    void preferenceResolvesExplicitThenPreferenceAndRejectsUnavailableDefault() {
        NodeRegistryService.HelloAck ack = pairNode("我的 Mac");
        assertThat(preferences.resolveForNewProject("t_1", "p_1", null).nodeId())
                .isEqualTo("server");
        assertThatThrownBy(() -> preferences.save(principal, ack.nodeId()))
                .isInstanceOf(NodeException.class)
                .extracting("code").isEqualTo("E_NODE_UNAVAILABLE");
        preferences.save(principal, "server");
        assertThat(preferences.get("t_1", "p_1").defaultNodeId()).isEqualTo("server");
        // 直接写入不可用节点偏好（模拟配对后离线），解析必须报 E_DEFAULT_NODE_UNAVAILABLE 而非回退。
        preferencesStore.save(new io.github.grandtheory.moss.domain.PrincipalNodePreference(
                "t_1", "p_1", ack.nodeId(), clock.now()));
        NodePreferenceService.PreferenceView view = preferences.get("t_1", "p_1");
        assertThat(view.defaultNodeId()).isEqualTo(ack.nodeId());
        assertThat(view.unavailable()).isNotNull();
        assertThatThrownBy(() -> preferences.resolveForNewProject("t_1", "p_1", null))
                .isInstanceOf(NodeException.class)
                .extracting("code").isEqualTo("E_DEFAULT_NODE_UNAVAILABLE");
    }

    @Test
    void createProjectProposalTokensConfirmEditsAndCompletesOnlyProject() {
        Session main = seedMain();
        NodeRegistryService.HelloAck ack = pairNode("我的 Mac");
        hub.attach(ack.nodeId(), new io.github.grandtheory.moss.application.port.NodeTransport() {
            @Override public void send(Map<String, Object> frame) {}
            @Override public void close(int code, String reason) {}
        });
        ConfirmationProposal proposal = confirmations.createProposal(
                principal, workspace, main.sessionId(), ConfirmationKind.CREATE_PROJECT,
                new ConfirmationTarget("周报整理", "旧描述", null, null, null, null,
                        "我的 Mac", null, null, null, null, null, null),
                "dp_1", "db_1", 0);
        assertThat(proposal.status()).isEqualTo(ConfirmationStatus.PENDING);
        assertThat(confirmations.target(proposal).projectDir()).isEqualTo("projects/周报整理");
        assertThat(tasks.list("t_1", "p_1", io.github.grandtheory.moss.application.port.ArchivedFilter.ALL))
                .isEmpty();
        ConfirmationService.TokenIssued token = confirmations.issueBrowserToken(
                "t_1", "p_1", proposal.proposalId());
        assertThat(token.token()).isNotBlank();
        ConfirmationProposal confirmed = confirmations.confirm(principal, workspace,
                proposal.proposalId(), token.token(),
                new ConfirmationService.ProposalEdits(
                        "官网改版", "新描述", "我的 Mac", null, null));
        assertThat(confirmed.status()).isEqualTo(ConfirmationStatus.EXECUTING);
        assertThat(confirmed.claimId()).isNotBlank();
        assertThat(confirmations.target(confirmed).projectDir()).isEqualTo("projects/官网改版");
        assertThat(confirmations.target(confirmed).description()).isEqualTo("新描述");
        assertThat(confirmations.target(confirmed).nodeId()).isEqualTo(ack.nodeId());
        assertThatThrownBy(() -> confirmations.confirm(principal, workspace,
                proposal.proposalId(), token.token(), ConfirmationService.ProposalEdits.none()))
                .isInstanceOf(ConfirmationException.class)
                .extracting("code").isEqualTo("E_CONFIRMATION_BUSY");
        ConfirmationProposal done = confirmations.completeExecution("t_1", "p_1",
                proposal.proposalId(), confirmed.claimId(),
                new io.github.grandtheory.moss.domain.ConfirmationResult(
                        "t_1", null, null, "projects/官网改版", ack.nodeId(), "done"));
        assertThat(done.status()).isEqualTo(ConfirmationStatus.CONFIRMED);
        assertThat(tasks.list("t_1", "p_1", io.github.grandtheory.moss.application.port.ArchivedFilter.ALL))
                .isEmpty();
    }

    @Test
    void newSessionProposalRequiresBriefAndFixedNodeAndCanChangeProject() {
        Session main = seedMain();
        Task serverTask = tasks.create(new Task("t_server", "t_1", "p_1", "w_1",
                "服务器项目", null, null, "tasks/t_server", clock.now(), clock.now(),
                null, "server"));
        Task other = tasks.create(new Task("t_other", "t_1", "p_1", "w_1",
                "另一个项目", null, null, "tasks/t_other", clock.now(), clock.now(),
                null, "server"));
        assertThat(serverTask.nodeId()).isEqualTo("server");
        assertThat(other.nodeId()).isEqualTo("server");
        ConfirmationProposal proposal = confirmations.createProposal(
                principal, workspace, main.sessionId(), ConfirmationKind.NEW_SESSION,
                new ConfirmationTarget(null, null, "会话A", "先调研", "t_server", null,
                        null, null, null, null, null, null, null),
                null, null, 0);
        ConfirmationService.TokenIssued token = confirmations.issueBrowserToken(
                "t_1", "p_1", proposal.proposalId());
        assertThatThrownBy(() -> confirmations.confirm(principal, workspace,
                proposal.proposalId(), token.token(),
                new ConfirmationService.ProposalEdits(null, null, "server", null, " ")))
                .isInstanceOf(ConfirmationException.class)
                .extracting("code").isEqualTo("E_BRIEF_REQUIRED");
        ConfirmationProposal confirmed = confirmations.confirm(principal, workspace,
                proposal.proposalId(), token.token(),
                new ConfirmationService.ProposalEdits(null, null, null, "t_other", "改去另一个项目"));
        ConfirmationTarget target = confirmations.target(confirmed);
        assertThat(target.taskId()).isEqualTo("t_other");
        assertThat(target.brief()).isEqualTo("改去另一个项目");
        assertThat(target.nodeId()).isEqualTo("server");
        assertThat(confirmations.view(confirmed).taskTitle()).isEqualTo("另一个项目");
    }
}
