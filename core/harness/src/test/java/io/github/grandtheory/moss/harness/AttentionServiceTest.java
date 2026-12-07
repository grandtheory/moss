package io.github.grandtheory.moss.harness;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.github.grandtheory.moss.application.AttentionService;
import io.github.grandtheory.moss.domain.AttentionItem;
import io.github.grandtheory.moss.domain.AttentionKind;
import io.github.grandtheory.moss.domain.AttentionState;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.PrincipalKind;
import io.github.grandtheory.moss.domain.PrincipalStatus;
import io.github.grandtheory.moss.harness.memory.InMemoryAttentionStore;
import io.github.grandtheory.moss.harness.memory.InMemorySessionEventStore;
import io.github.grandtheory.moss.harness.support.FixedClock;
import io.github.grandtheory.moss.harness.support.SequentialIdGenerator;

class AttentionServiceTest {

    @Test
    void dedupesOpenItemsAndWritesResolveEvent() {
        var events = new InMemorySessionEventStore();
        var service = new AttentionService(
                new InMemoryAttentionStore(), events, new SequentialIdGenerator(),
                new FixedClock(Instant.parse("2026-12-07T00:00:00Z")));
        Principal principal = new Principal("p_attention_service", "t_attention_service",
                PrincipalKind.HUMAN, null, "Attention", 31002, PrincipalStatus.ACTIVE);

        AttentionItem first = service.open(principal, "t_1", "s_1", AttentionKind.REVIEW,
                "等验收", "body", null, null, "review:s_1");
        AttentionItem duplicate = service.open(principal, "t_1", "s_1", AttentionKind.REVIEW,
                "等验收", "body", null, null, "review:s_1");
        assertThat(first.attentionId()).isEqualTo("att_1");
        assertThat(duplicate.attentionId()).isEqualTo("att_1");
        assertThat(service.listOpen("t_attention_service", "p_attention_service"))
                .containsExactly(first);
        assertThat(events.listAfter("s_1", 0, 10)).hasSize(1);
        assertThat(events.listAfter("s_1", 0, 10).getFirst().type())
                .isEqualTo(io.github.grandtheory.moss.domain.SessionEventType.ATTENTION_CREATED);

        service.resolve("att_1", AttentionState.RESOLVED, "user");
        assertThat(service.listOpen("t_attention_service", "p_attention_service")).isEmpty();
        assertThat(events.listAfter("s_1", 0, 10)).hasSize(2);
        assertThatThrownBy(() -> service.resolve(
                "att_1", AttentionState.CANCELLED, "user"))
                .isInstanceOf(IllegalStateException.class);
    }
}
