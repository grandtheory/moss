package io.github.grandtheory.moss.domain;

import java.time.Instant;
import java.util.regex.Pattern;

/** 某个 Principal 对 producer + kind 的投递策略。 */
public record AttentionPolicy(
        String producer,
        String kind,
        boolean enabled,
        Integer ttlSeconds,
        Instant updatedAt) {

    private static final Pattern PRODUCER = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Pattern KIND = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");

    public AttentionPolicy {
        if (producer == null || !PRODUCER.matcher(producer).matches()) {
            throw new IllegalArgumentException("producer 格式不合法: " + producer);
        }
        if (kind == null || !KIND.matcher(kind).matches()) {
            throw new IllegalArgumentException("kind 格式不合法: " + kind);
        }
        if (ttlSeconds != null && ttlSeconds <= 0) {
            throw new IllegalArgumentException("ttlSeconds 必须是正整数");
        }
    }
}
