package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.grandtheory.moss.application.port.AttentionPolicyStore;
import io.github.grandtheory.moss.application.port.Clock;
import io.github.grandtheory.moss.application.port.IdGenerator;
import io.github.grandtheory.moss.application.port.SessionEventStore;
import io.github.grandtheory.moss.domain.AttentionPolicy;
import io.github.grandtheory.moss.domain.Principal;
import io.github.grandtheory.moss.domain.SessionEvent;
import io.github.grandtheory.moss.domain.SessionEventType;

/** 默认策略 + 每个 Principal 的覆盖。 */
public final class AttentionPolicyService {

    public static final String DEFAULT_APPROVAL_PRODUCER = "moss.approval";
    public static final String DEFAULT_TOOL_PRODUCER = "moss.tools";
    public static final String DEFAULT_EVENT_PRODUCER = "moss.core.events";

    private static final List<AttentionPolicy> DEFAULTS = List.of(
            new AttentionPolicy(DEFAULT_APPROVAL_PRODUCER, "APPROVAL", true, null, null),
            new AttentionPolicy(DEFAULT_TOOL_PRODUCER, "ASK_QUESTION", true, null, null),
            new AttentionPolicy(DEFAULT_TOOL_PRODUCER, "TOOL_APPROVAL", true, null, null),
            new AttentionPolicy(DEFAULT_EVENT_PRODUCER, "TURN_COMPLETED", false, null, null),
            new AttentionPolicy(DEFAULT_EVENT_PRODUCER, "TURN_ERROR", false, null, null));

    private final AttentionPolicyStore store;
    private final SessionEventStore events;
    private final IdGenerator ids;
    private final Clock clock;

    public AttentionPolicyService(AttentionPolicyStore store, SessionEventStore events,
                                  IdGenerator ids, Clock clock) {
        this.store = store;
        this.events = events;
        this.ids = ids;
        this.clock = clock;
    }

    public List<AttentionPolicy> effective(Principal principal) {
        Map<String, AttentionPolicy> rules = new LinkedHashMap<>();
        for (AttentionPolicy rule : DEFAULTS) {
            rules.put(key(rule), rule);
        }
        for (AttentionPolicy rule : store.list(
                principal.tenantId(), principal.principalId())) {
            rules.put(key(rule), rule);
        }
        return List.copyOf(rules.values());
    }

    public boolean isEnabled(Principal principal, String producer, String kind) {
        return effective(principal).stream()
                .filter(rule -> rule.producer().equals(producer) && rule.kind().equals(kind))
                .findFirst()
                .map(AttentionPolicy::enabled)
                .orElse(false);
    }

    public Integer ttlSeconds(Principal principal, String producer, String kind) {
        return effective(principal).stream()
                .filter(rule -> rule.producer().equals(producer) && rule.kind().equals(kind))
                .findFirst()
                .map(AttentionPolicy::ttlSeconds)
                .orElse(null);
    }

    /** 插件加载时的 producer 注册；只插入缺失行，不覆盖用户显式设置。 */
    public void register(Principal principal, String producer, List<AttentionPolicy> kinds) {
        if (kinds == null || kinds.isEmpty()) {
            throw new IllegalArgumentException("kinds 不能为空");
        }
        boolean changed = false;
        List<AttentionPolicy> normalized = new ArrayList<>();
        Instant now = clock.now();
        for (AttentionPolicy kind : kinds) {
            if (kind == null || !producer.equals(kind.producer())) {
                throw new IllegalArgumentException("kind 的 producer 与注册 producer 不一致");
            }
            AttentionPolicy rule = new AttentionPolicy(
                    producer, kind.kind(), kind.enabled(), kind.ttlSeconds(), now);
            changed |= store.insertIfAbsent(
                    principal.tenantId(), principal.principalId(), rule);
            normalized.add(rule);
        }
        if (changed) {
            append(principal, SessionEventType.ATTENTION_PRODUCER_REGISTERED,
                    registeredPayload(producer, normalized));
        }
    }

    /** 显式覆盖；已有行更新。 */
    public List<AttentionPolicy> update(Principal principal, List<AttentionPolicy> rules) {
        if (rules == null || rules.isEmpty()) {
            throw new IllegalArgumentException("policies 不能为空");
        }
        Instant now = clock.now();
        List<AttentionPolicy> saved = new ArrayList<>();
        for (AttentionPolicy rule : rules) {
            AttentionPolicy normalized = new AttentionPolicy(
                    rule.producer(), rule.kind(), rule.enabled(), rule.ttlSeconds(), now);
            store.save(principal.tenantId(), principal.principalId(), normalized);
            saved.add(normalized);
            append(principal, SessionEventType.ATTENTION_POLICY_UPDATED,
                    updatedPayload(normalized));
        }
        return effective(principal);
    }

    private static String key(AttentionPolicy rule) {
        return rule.producer() + "\u0000" + rule.kind();
    }

    private static String registeredPayload(String producer, List<AttentionPolicy> kinds) {
        StringBuilder out = new StringBuilder()
                .append("{\"producer\":").append(JsonText.quote(producer))
                .append(",\"kinds\":[");
        for (int i = 0; i < kinds.size(); i++) {
            if (i > 0) {
                out.append(',');
            }
            AttentionPolicy kind = kinds.get(i);
            out.append("{\"kind\":").append(JsonText.quote(kind.kind()))
                    .append(",\"enabled\":").append(kind.enabled())
                    .append(",\"ttlSeconds\":").append(kind.ttlSeconds() == null
                            ? "null" : kind.ttlSeconds())
                    .append('}');
        }
        return out.append("]}").toString();
    }

    private static String updatedPayload(AttentionPolicy rule) {
        return "{\"producer\":" + JsonText.quote(rule.producer())
                + ",\"kind\":" + JsonText.quote(rule.kind())
                + ",\"enabled\":" + rule.enabled()
                + ",\"ttlSeconds\":" + (rule.ttlSeconds() == null
                        ? "null" : rule.ttlSeconds())
                + "}";
    }

    private void append(Principal principal, SessionEventType type, String payload) {
        if (events == null) {
            return;
        }
        Instant now = clock.now();
        events.append(new SessionEvent(
                0, ids.next("evt_"), principal.tenantId(), principal.principalId(),
                null, "principal-" + principal.principalId(), type, payload, now));
    }
}
