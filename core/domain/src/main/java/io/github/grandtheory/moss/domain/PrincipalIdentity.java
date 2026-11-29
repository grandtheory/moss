package io.github.grandtheory.moss.domain;

import java.util.regex.Pattern;

/**
 * 一个渠道身份到 Principal 的映射。
 *
 * <p>`provider` 是稳定的渠道名（如 `cli`、`feishu`），`externalId` 是该渠道自己的
 * 用户标识（如 CLI 账号、飞书 union_id）。同一 `(tenant, provider, externalId)`
 * 只能指向一个 Principal。
 */
public record PrincipalIdentity(
        String tenantId,
        String principalId,
        String provider,
        String externalId) {

    private static final Pattern PROVIDER = Pattern.compile("[a-z][a-z0-9_-]*");

    public PrincipalIdentity {
        DomainChecks.requireId(tenantId, "tenantId");
        DomainChecks.requireId(principalId, "principalId");
        DomainChecks.requireText(provider, "provider");
        DomainChecks.requireText(externalId, "externalId");
        if (!PROVIDER.matcher(provider).matches()) {
            throw new IllegalArgumentException("provider 只允许小写字母、数字、_ 和 -: " + provider);
        }
        for (int i = 0; i < externalId.length(); i++) {
            if (Character.isISOControl(externalId.charAt(i))) {
                throw new IllegalArgumentException("externalId 不能包含控制字符");
            }
        }
    }
}
