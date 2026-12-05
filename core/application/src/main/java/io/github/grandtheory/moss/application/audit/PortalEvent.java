package io.github.grandtheory.moss.application.audit;

import java.time.Instant;

/**
 * 一条门户审计事实：登录、登出、Host 生命周期。
 *
 * <p>只保存稳定原因码和 {@code sub}（伪匿名）；不保存 token、Cookie、DSH URL、
 * 消息正文或工具参数。
 */
public record PortalEvent(
        String eventId,
        String tenantId,
        String principalId,
        String provider,
        String subject,
        PortalEventType type,
        String detail,
        Instant at) {

    public PortalEvent {
        requireText(eventId, "eventId");
        requireText(tenantId, "tenantId");
        requireText(provider, "provider");
        if (type == null) {
            throw new IllegalArgumentException("type 不能为空");
        }
        if (at == null) {
            throw new IllegalArgumentException("at 不能为空");
        }
    }

    private static void requireText(String value, String field) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(field + " 不能为空");
        }
    }
}
