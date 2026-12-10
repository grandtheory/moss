package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.AttentionEnvelope;
import io.github.grandtheory.moss.application.AttentionPolicyException;
import io.github.grandtheory.moss.application.AttentionPolicyService;
import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.application.AttentionTransitionException;
import io.github.grandtheory.moss.application.port.AttentionQuery;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.domain.SessionEventType;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionPolicyStore;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class AttentionServiceTest {

    private static final Instant NOW = Instant.parse("2026-12-10T00:00:00Z");

    @Test
    void dedupesOpenItemsAndWritesTransitionEvents() {
        var events = new InMemorySessionEventStore();
        var ids = new SequentialIdGenerator();
        var clock = new FixedClock(NOW);
        var policies = new AttentionPolicyService(
                new InMemoryAttentionPolicyStore(), events, ids, clock);
        var service = new AttentionService(
                new InMemoryAttentionStore(), policies, events, null, null, ids, clock);
        Principal principal = new Principal("p_attention_service", "t_attention_service",
                PrincipalKind.HUMAN, null, "Attention", 31002, PrincipalStatus.ACTIVE);

        AttentionEnvelope envelope = new AttentionEnvelope(
                1, "moss.approval", "APPROVAL", "等审批", "body",
                null, null, "[]", false, "approval:1", null, null);
        AttentionItem first = service.emit(principal, envelope);
        AttentionItem duplicate = service.emit(principal, envelope);
        assertThat(first.attentionId()).isEqualTo("att_1");
        assertThat(duplicate.attentionId()).isEqualTo("att_1");
        assertThat(service.list(principal, AttentionQuery.open(10))).containsExactly(first);
        assertThat(events.listAfter("principal-p_attention_service", 0, 10)).hasSize(1);
        assertThat(events.listAfter("principal-p_attention_service", 0, 10).getFirst().type())
                .isEqualTo(SessionEventType.ATTENTION_CREATED);

        AttentionItem resolved = service.transition(
                principal, "att_1", AttentionState.RESOLVED, "user", "approved");
        assertThat(resolved.state()).isEqualTo(AttentionState.RESOLVED);
        assertThat(resolved.resolvedBy()).isEqualTo("user");
        assertThat(service.list(principal, AttentionQuery.open(10))).isEmpty();
        assertThat(events.listAfter("principal-p_attention_service", 0, 10)).hasSize(2);
        assertThat(events.listAfter("principal-p_attention_service", 0, 10).get(1).type())
                .isEqualTo(SessionEventType.ATTENTION_RESOLVED);
        assertThat(events.listAfter("principal-p_attention_service", 0, 10).get(1).payload())
                .contains("\"by\":\"user\"").contains("\"reason\":\"approved\"");

        assertThatThrownBy(() -> service.transition(
                principal, "att_1", AttentionState.CANCELLED, "user", null))
                .isInstanceOf(AttentionTransitionException.class);
    }

    @Test
    void rejectsProducerWithoutPolicy() {
        var ids = new SequentialIdGenerator();
        var clock = new FixedClock(NOW);
        var policies = new AttentionPolicyService(
                new InMemoryAttentionPolicyStore(), null, ids, clock);
        var service = new AttentionService(
                new InMemoryAttentionStore(), policies, null, null, null, ids, clock);
        Principal principal = new Principal("p_policy", "t_policy",
                PrincipalKind.HUMAN, null, "Policy", 31003, PrincipalStatus.ACTIVE);

        policies.register(principal, "acme.review", java.util.List.of(
                new io.github.grandtheory.moss.domain.AttentionPolicy(
                        "acme.review", "REVIEW", false, null, null)));
        assertThatThrownBy(() -> service.emit(principal, new AttentionEnvelope(
                1, "acme.review", "REVIEW", "评审", null,
                null, null, null, true, null, null, null)))
                .isInstanceOf(AttentionPolicyException.class);
    }

    @Test
    void registeredDefaultsDoNotOverrideExplicitPolicy() {
        var ids = new SequentialIdGenerator();
        var clock = new FixedClock(NOW);
        var policies = new AttentionPolicyService(
                new InMemoryAttentionPolicyStore(), null, ids, clock);
        Principal principal = new Principal("p_register", "t_register",
                PrincipalKind.HUMAN, null, "Register", 31005, PrincipalStatus.ACTIVE);

        policies.register(principal, "acme.review", java.util.List.of(
                new io.github.grandtheory.moss.domain.AttentionPolicy(
                        "acme.review", "REVIEW", true, null, null)));
        assertThat(policies.isEnabled(principal, "acme.review", "REVIEW")).isTrue();

        policies.update(principal, java.util.List.of(
                new io.github.grandtheory.moss.domain.AttentionPolicy(
                        "acme.review", "REVIEW", false, null, null)));
        policies.register(principal, "acme.review", java.util.List.of(
                new io.github.grandtheory.moss.domain.AttentionPolicy(
                        "acme.review", "REVIEW", true, null, null)));
        assertThat(policies.isEnabled(principal, "acme.review", "REVIEW")).isFalse();
    }

    @Test
    void usesPolicyTtlWhenEnvelopeHasNoExpiry() {
        var ids = new SequentialIdGenerator();
        var clock = new FixedClock(NOW);
        var policies = new AttentionPolicyService(
                new InMemoryAttentionPolicyStore(), null, ids, clock);
        var service = new AttentionService(
                new InMemoryAttentionStore(), policies, null, null, null, ids, clock);
        Principal principal = new Principal("p_ttl", "t_ttl",
                PrincipalKind.HUMAN, null, "Ttl", 31006, PrincipalStatus.ACTIVE);
        policies.update(principal, java.util.List.of(
                new io.github.grandtheory.moss.domain.AttentionPolicy(
                        "moss.approval", "APPROVAL", true, 30, null)));

        AttentionItem created = service.emit(principal, new AttentionEnvelope(
                1, "moss.approval", "APPROVAL", "策略 TTL", null,
                null, null, null, true, null, null, null));
        assertThat(created.expiresAt()).isEqualTo(NOW.plusSeconds(30));
    }

    @Test
    void expiresByExplicitTtl() {
        var ids = new SequentialIdGenerator();
        var clock = new FixedClock(NOW);
        var policies = new AttentionPolicyService(
                new InMemoryAttentionPolicyStore(), null, ids, clock);
        var service = new AttentionService(
                new InMemoryAttentionStore(), policies, null, null, null, ids, clock);
        Principal principal = new Principal("p_expire", "t_expire",
                PrincipalKind.HUMAN, null, "Expire", 31004, PrincipalStatus.ACTIVE);

        AttentionItem created = service.emit(principal, new AttentionEnvelope(
                1, "moss.approval", "APPROVAL", "会过期", null,
                null, null, null, true, null, NOW.plusSeconds(60), null));
        assertThat(created.expiresAt()).isEqualTo(NOW.plusSeconds(60));
        assertThat(service.expire(principal, NOW.plusSeconds(30))).isZero();
        assertThat(service.expire(principal, NOW.plusSeconds(61))).isEqualTo(1);
        assertThat(service.expire(principal, NOW.plusSeconds(62))).isZero();
        assertThat(service.get(principal, created.attentionId()).state())
                .isEqualTo(AttentionState.EXPIRED);
    }
}
