package io.github.grandtheory.moss.application;

import java.time.Instant;
import java.util.regex.Pattern;

/** producer 投递到 inbox 的标准信封（schemaVersion 1）。 */
public record AttentionEnvelope(
        int schemaVersion,
        String producer,
        String kind,
        String title,
        String body,
        String taskId,
        String sessionId,
        String actions,
        boolean dismissible,
        String dedupeKey,
        Instant expiresAt,
        String payload,
        String assignmentId) {

    private static final Pattern PRODUCER = Pattern.compile("^[a-z0-9][a-z0-9._-]{0,63}$");
    private static final Pattern KIND = Pattern.compile("^[A-Z][A-Z0-9_]{1,63}$");
    private static final int TITLE_MAX = 200;
    private static final int BODY_MAX = 4000;

    public AttentionEnvelope {
        if (schemaVersion != 1) {
            throw new IllegalArgumentException("不支持的 schemaVersion: " + schemaVersion);
        }
        if (producer == null || !PRODUCER.matcher(producer).matches()) {
            throw new IllegalArgumentException("producer 格式不合法");
        }
        if (kind == null || !KIND.matcher(kind).matches()) {
            throw new IllegalArgumentException("kind 格式不合法");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("title 不能为空");
        }
        if (title.length() > TITLE_MAX) {
            throw new IllegalArgumentException("title 超过 " + TITLE_MAX + " 字符");
        }
        if (body != null && body.length() > BODY_MAX) {
            throw new IllegalArgumentException("body 超过 " + BODY_MAX + " 字符");
        }
        if (actions == null) {
            actions = "[]";
        }
        if (payload == null) {
            payload = "null";
        }
        if (dedupeKey != null && dedupeKey.length() > 200) {
            throw new IllegalArgumentException("dedupeKey 超过 200 字符");
        }
        if (assignmentId != null && assignmentId.isBlank()) {
            throw new IllegalArgumentException("assignmentId 不能为空白");
        }
    }

    /** 兼容 v37 之前的 12 参调用：无 Assignment 关联。 */
    public AttentionEnvelope(int schemaVersion, String producer, String kind, String title,
                             String body, String taskId, String sessionId, String actions,
                             boolean dismissible, String dedupeKey, Instant expiresAt,
                             String payload) {
        this(schemaVersion, producer, kind, title, body, taskId, sessionId, actions,
                dismissible, dedupeKey, expiresAt, payload, null);
    }
}
