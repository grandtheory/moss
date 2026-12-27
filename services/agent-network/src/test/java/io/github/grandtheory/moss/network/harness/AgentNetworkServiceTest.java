package io.github.grandtheory.moss.network.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.grandtheory.moss.network.application.AgentNetworkService;
import io.github.grandtheory.moss.network.application.GrantCapabilityAuthorizer;
import io.github.grandtheory.moss.network.application.port.AgentEndpointControl;
import io.github.grandtheory.moss.network.application.port.AgentTransport;
import io.github.grandtheory.moss.network.application.port.DelegationTokenPort;
import io.github.grandtheory.moss.network.domain.AgentAuditRecord;
import io.github.grandtheory.moss.network.domain.AgentErrorCode;
import io.github.grandtheory.moss.network.domain.AgentEvent;
import io.github.grandtheory.moss.network.domain.AgentGrant;
import io.github.grandtheory.moss.network.domain.AgentHealth;
import io.github.grandtheory.moss.network.domain.AgentInstance;
import io.github.grandtheory.moss.network.domain.AgentNetworkException;
import io.github.grandtheory.moss.network.domain.AgentPage;
import io.github.grandtheory.moss.network.domain.AgentQuery;
import io.github.grandtheory.moss.network.domain.AuditDecision;
import io.github.grandtheory.moss.network.domain.Capability;
import io.github.grandtheory.moss.network.domain.CommandOutcome;
import io.github.grandtheory.moss.network.domain.DelegationToken;
import io.github.grandtheory.moss.network.domain.OperationDescriptor;
import io.github.grandtheory.moss.network.domain.ResourceScope;
import io.github.grandtheory.moss.network.domain.SubjectContext;
import io.github.grandtheory.moss.network.domain.Visibility;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class AgentNetworkServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-25T12:00:00Z");
    private static final Clock CLOCK = Clock.fixed(NOW, ZoneOffset.UTC);
    private static final SubjectContext ALICE = new SubjectContext("t1", "principal:alice", "main:alice");
    private static final SubjectContext BOB = new SubjectContext("t1", "principal:bob", "main:bob");

    private InMemoryAgentDirectory directory;
    private InMemoryAgentGrantStore grants;
    private InMemoryDelegationTokenPort tokens;
    private InMemoryAgentAuditStore auditStore;
    private GrantCapabilityAuthorizer authorizer;
    private FakeProjectAgentAdapter adapter;
    private AgentTransport transport;
    private AgentNetworkService service;
    private AgentInstance instance;

    @BeforeEach
    void setUp() {
        directory = new InMemoryAgentDirectory();
        grants = new InMemoryAgentGrantStore();
        tokens = new InMemoryDelegationTokenPort();
        auditStore = new InMemoryAgentAuditStore();
        authorizer = new GrantCapabilityAuthorizer(directory, grants);
        instance = instance("agent-local-alice", "principal:alice", Visibility.SHARED);
        directory.register(instance);
        adapter = new FakeProjectAgentAdapter(instance, CLOCK);
        Map<String, AgentEndpointControl> endpoints = Map.of(instance.agentId(), adapter);
        transport = new InProcessAgentTransport(endpoints);
        service = new AgentNetworkService(directory, grants, tokens, authorizer, transport,
                auditStore, endpoints, CLOCK);
    }

    @Test
    void ownerSeesOwnLocalInstanceAndOthersDoNot() {
        assertThat(service.discover(ALICE)).extracting(AgentInstance::agentId)
                .containsExactly("agent-local-alice");
        assertThat(service.discover(BOB)).isEmpty();

        assertThatThrownBy(() -> service.describe(BOB, "agent-local-alice"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> service.help(BOB, "agent-local-alice"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);
    }

    @Test
    void privateInstanceStaysInvisibleEvenWithGrant() {
        AgentInstance privateInstance = instance("agent-private-alice", "principal:alice", Visibility.PRIVATE);
        directory.register(privateInstance);
        grants.save(grant("g-private", "principal:bob", "main:bob", "agent-private-alice",
                Set.of("discover", "inspect"), ResourceScope.empty()));

        assertThat(service.discover(BOB)).extracting(AgentInstance::agentId)
                .doesNotContain("agent-private-alice");
        assertThatThrownBy(() -> service.describe(BOB, "agent-private-alice"))
                .isInstanceOf(AgentNetworkException.class);
    }

    @Test
    void progressiveExposureFiltersHelpAndRejectsUnauthorizedOperation() {
        grants.save(grant("g-bob", "principal:bob", "main:bob", "agent-local-alice",
                Set.of("discover", "inspect", "project:read", "session:read", "session:create"),
                ResourceScope.empty()));

        assertThat(service.discover(BOB)).extracting(AgentInstance::agentId)
                .containsExactly("agent-local-alice");
        assertThat(service.describe(BOB, "agent-local-alice").agentId()).isEqualTo("agent-local-alice");

        List<OperationDescriptor> help = service.help(BOB, "agent-local-alice");
        assertThat(help).extracting(OperationDescriptor::name)
                .contains("session.create", "project.list")
                .doesNotContain("session.rename", "session.cancel");

        CommandOutcome created = service.invoke(BOB, List.of("control:portal"), "agent-local-alice",
                "session.create", Map.of("title", "修复登录"), ResourceScope.empty(), "idem-1", "corr-1");
        assertThat(created.ack().accepted()).isTrue();
        assertThat(created.ack().duplicate()).isFalse();
        assertThat(created.result().payload()).containsKey("sessionId");

        assertThatThrownBy(() -> service.invoke(BOB, List.of("control:portal"), "agent-local-alice",
                "session.rename", Map.of("sessionId", "s_1", "title", "x"),
                ResourceScope.empty(), "idem-2", "corr-2"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);

        List<AgentAuditRecord> audits = auditStore.list();
        assertThat(audits).anyMatch(record -> record.decision() == AuditDecision.ALLOW
                && "session.create".equals(record.operation()));
        assertThat(audits).anyMatch(record -> record.decision() == AuditDecision.DENY
                && "session.rename".equals(record.operation()));
    }

    @Test
    void discoveryFiltersAndPaginates() {
        directory.register(instance("agent-a-other", "principal:alice", Visibility.PRIVATE));
        AgentPage first = service.discover(ALICE, new AgentQuery(null, null, null, null, 1));
        assertThat(first.items()).hasSize(1);
        assertThat(first.items().get(0).agentId()).isEqualTo("agent-a-other");
        assertThat(first.nextCursor()).isEqualTo("1");

        AgentPage second = service.discover(ALICE, new AgentQuery(null, null, null, first.nextCursor(), 1));
        assertThat(second.items()).hasSize(1);
        assertThat(second.items().get(0).agentId()).isEqualTo("agent-local-alice");
        assertThat(second.nextCursor()).isNull();

        AgentPage noMatch = service.discover(ALICE, new AgentQuery("no.such.type", null, null, null, 10));
        assertThat(noMatch.items()).isEmpty();
    }

    @Test
    void snapshotReturnsLatestSequenceAndCursor() {
        CommandOutcome created = service.invoke(ALICE, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "快照"), ResourceScope.empty(), "idem-snap", "corr-snap");
        String sessionId = String.valueOf(created.result().payload().get("sessionId"));
        service.invoke(ALICE, List.of(), "agent-local-alice", "session.message.append",
                Map.of("sessionId", sessionId, "message", "one"), ResourceScope.empty(), "idem-snap-2", "corr-snap-2");

        var snapshot = service.snapshot(ALICE, "agent-local-alice", sessionId, 0);
        assertThat(snapshot.latestEventSeq()).isEqualTo(2);
        assertThat(snapshot.events()).hasSize(2);
        assertThat(service.snapshot(ALICE, "agent-local-alice", sessionId, 1).events()).hasSize(1);
    }

    @Test
    void resourceScopeMismatchIsDenied() {
        grants.save(grant("g-bob-scope", "principal:bob", "main:bob", "agent-local-alice",
                Set.of("discover", "inspect", "project:read", "session:create"),
                ResourceScope.of("projectId", "p_1")));

        assertThatThrownBy(() -> service.invoke(BOB, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "x"), ResourceScope.of("projectId", "p_2"),
                "idem-scope", "corr-scope"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> service.invoke(BOB, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "x"), ResourceScope.empty(),
                "idem-scope-empty", "corr-scope-empty"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);

        CommandOutcome ok = service.invoke(BOB, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "x"), ResourceScope.of("projectId", "p_1"),
                "idem-scope-ok", "corr-scope-ok");
        assertThat(ok.result().status().name()).isEqualTo("SUCCESS");
    }

    @Test
    void helpReturnsSingleOperationAndUnsupportedOperationIsRejected() {
        assertThat(service.help(ALICE, "agent-local-alice", "session.create").name())
                .isEqualTo("session.create");
        assertThatThrownBy(() -> service.help(ALICE, "agent-local-alice", "session.delete"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);
        assertThatThrownBy(() -> service.invoke(ALICE, List.of(), "agent-local-alice",
                "session.delete", Map.of(), ResourceScope.empty(), "idem-delete", "corr-delete"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.UNSUPPORTED);
    }

    @Test
    void wildcardGrantStillRespectsResourceScope() {
        grants.save(grant("g-bob-wild", "principal:bob", "main:bob", "agent-local-alice",
                Set.of("*"), ResourceScope.of("projectId", "p_1")));
        assertThatThrownBy(() -> service.invoke(BOB, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "x"), ResourceScope.of("projectId", "p_2"),
                "idem-wild-1", "corr-wild-1"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.NOT_FOUND);
        CommandOutcome ok = service.invoke(BOB, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "x"), ResourceScope.of("projectId", "p_1"),
                "idem-wild-2", "corr-wild-2");
        assertThat(ok.result().status().name()).isEqualTo("SUCCESS");
    }

    @Test
    void missingEndpointReturnsUnavailable() {
        directory.register(instance("agent-no-endpoint", "principal:alice", Visibility.SHARED));
        assertThatThrownBy(() -> service.describe(ALICE, "agent-no-endpoint"))
                .isInstanceOf(AgentNetworkException.class)
                .extracting(e -> ((AgentNetworkException) e).code())
                .isEqualTo(AgentErrorCode.UNAVAILABLE);
    }

    @Test
    void idempotencyKeyIsScopedToSubjectAndOperation() {
        grants.save(grant("g-bob-idem", "principal:bob", "main:bob", "agent-local-alice",
                Set.of("discover", "inspect", "project:create", "session:create"),
                ResourceScope.empty()));
        CommandOutcome alice = service.invoke(ALICE, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "a"), ResourceScope.empty(), "same", "corr-a");
        CommandOutcome bob = service.invoke(BOB, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "b"), ResourceScope.empty(), "same", "corr-b");
        assertThat(alice.ack().duplicate()).isFalse();
        assertThat(bob.ack().duplicate()).isFalse();
        assertThat(bob.result().payload().get("sessionId"))
                .isNotEqualTo(alice.result().payload().get("sessionId"));

        CommandOutcome project = service.invoke(ALICE, List.of(), "agent-local-alice",
                "project.create", Map.of("title", "p"), ResourceScope.empty(), "same", "corr-p");
        assertThat(project.ack().duplicate()).isFalse();
        assertThat(project.result().payload()).containsKey("projectId");
    }

    @Test
    void idempotencyKeyReturnsFirstResultAndDoesNotDuplicateEvents() {
        CommandOutcome first = service.invoke(ALICE, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "幂等"), ResourceScope.empty(), "idem-dup", "corr-dup");
        String sessionId = String.valueOf(first.result().payload().get("sessionId"));

        CommandOutcome second = service.invoke(ALICE, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "幂等"), ResourceScope.empty(), "idem-dup", "corr-dup-2");
        assertThat(second.ack().duplicate()).isTrue();
        assertThat(second.result().duplicate()).isTrue();
        assertThat(second.result().payload().get("sessionId")).isEqualTo(sessionId);

        List<AgentEvent> events = service.events(ALICE, "agent-local-alice", sessionId, 0);
        assertThat(events).hasSize(1);
        assertThat(events.get(0).sequence()).isEqualTo(1);
    }

    @Test
    void eventsAreSequencedAndCursorResumes() {
        CommandOutcome created = service.invoke(ALICE, List.of(), "agent-local-alice",
                "session.create", Map.of("title", "事件"), ResourceScope.empty(), "idem-e1", "corr-e1");
        String sessionId = String.valueOf(created.result().payload().get("sessionId"));
        service.invoke(ALICE, List.of(), "agent-local-alice", "session.message.append",
                Map.of("sessionId", sessionId, "message", "hi-1"), ResourceScope.empty(), "idem-e2", "corr-e2");
        service.invoke(ALICE, List.of(), "agent-local-alice", "session.message.append",
                Map.of("sessionId", sessionId, "message", "hi-2"), ResourceScope.empty(), "idem-e3", "corr-e3");

        List<AgentEvent> all = service.events(ALICE, "agent-local-alice", sessionId, 0);
        assertThat(all).extracting(AgentEvent::sequence).containsExactly(1L, 2L, 3L);
        assertThat(all).extracting(AgentEvent::type)
                .containsExactly("session.created", "message.appended", "message.appended");

        List<AgentEvent> afterFirst = service.events(ALICE, "agent-local-alice", sessionId, 1);
        assertThat(afterFirst).extracting(AgentEvent::sequence).containsExactly(2L, 3L);
    }

    @Test
    void revokedGrantImmediatelyDenies() {
        grants.save(grant("g-revoke", "principal:bob", "main:bob", "agent-local-alice",
                Set.of("discover", "inspect"), ResourceScope.empty()));
        assertThat(service.discover(BOB)).hasSize(1);

        grants.revoke("g-revoke", NOW);
        assertThat(service.discover(BOB)).isEmpty();
        assertThatThrownBy(() -> service.describe(BOB, "agent-local-alice"))
                .isInstanceOf(AgentNetworkException.class);
    }

    @Test
    void delegationTokenAttenuatesAndCannotBeAmplified() {
        DelegationToken root = tokens.issue(
                ALICE,
                List.of("main-agent:alice"),
                "agent-b",
                Set.of("session:read", "session:create", "session:control"),
                ResourceScope.of("projectId", "p_1"),
                NOW.plusSeconds(60),
                2,
                NOW);
        tokens.verify(root, "agent-b", NOW);

        DelegationToken child = tokens.attenuate(root, "agent-b", "agent-c",
                Set.of("session:read"), ResourceScope.of("projectId", "p_1"),
                NOW.plusSeconds(30), 2, NOW);
        assertThat(child.depth()).isEqualTo(1);
        assertThat(child.actors()).containsExactly("main-agent:alice", "agent-b");
        tokens.verify(child, "agent-c", NOW);

        assertThatThrownBy(() -> tokens.attenuate(root, "agent-b", "agent-c",
                Set.of("session:control", "session:delete"), ResourceScope.empty(),
                NOW.plusSeconds(30), 2, NOW))
                .isInstanceOf(AgentNetworkException.class);
        assertThatThrownBy(() -> tokens.attenuate(root, "agent-b", "agent-c",
                Set.of("session:read"), ResourceScope.of("projectId", "p_2"),
                NOW.plusSeconds(30), 2, NOW))
                .isInstanceOf(AgentNetworkException.class);
        assertThatThrownBy(() -> tokens.attenuate(root, "agent-b", "agent-c",
                Set.of("session:read"), ResourceScope.empty(),
                NOW.plusSeconds(30), 2, NOW))
                .isInstanceOf(AgentNetworkException.class);
        assertThatThrownBy(() -> tokens.attenuate(root, null, "agent-c",
                Set.of("session:read"), ResourceScope.of("projectId", "p_1"),
                NOW.plusSeconds(30), 2, NOW))
                .isInstanceOf(AgentNetworkException.class);
        assertThatThrownBy(() -> tokens.verify(root, "agent-wrong", NOW))
                .isInstanceOf(AgentNetworkException.class);

        tokens.revoke(child.delegationId(), NOW);
        assertThatThrownBy(() -> tokens.verify(child, "agent-c", NOW))
                .isInstanceOf(AgentNetworkException.class);
    }

    @Test
    void expiredTokenIsRejected() {
        DelegationToken expired = tokens.issue(
                ALICE, List.of(), "agent-b", Set.of("session:read"), ResourceScope.empty(),
                NOW.minusSeconds(1), 0, NOW.minusSeconds(60));
        assertThatThrownBy(() -> tokens.verify(expired, "agent-b", NOW))
                .isInstanceOf(AgentNetworkException.class);
    }

    private static AgentInstance instance(String agentId, String owner, Visibility visibility) {
        return new AgentInstance(
                agentId,
                "moss.project-agent",
                "inst-" + agentId,
                "t1",
                owner,
                "fake-local",
                "fake-runtime",
                "Local Project Agent",
                "fake project agent",
                "v1",
                "v1",
                "fake",
                "v1",
                List.of(new Capability("project", "项目", io.github.grandtheory.moss.network.domain.OperationVisibility.INSPECT)),
                "local-projects",
                visibility,
                AgentHealth.ONLINE,
                NOW,
                NOW,
                null);
    }

    private static AgentGrant grant(
            String grantId, String grantee, String context, String agentId, Set<String> actions, ResourceScope scope) {
        return new AgentGrant(
                grantId, "t1", "principal:alice", grantee, context, agentId, actions, scope,
                NOW.plusSeconds(300), null, NOW);
    }
}
