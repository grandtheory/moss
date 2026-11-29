package io.github.grandtheory.moss.domain;

/**
 * 业务身份。渠道认证出来的 {@code accountId} 只用于找到 Principal；
 * 之后的 Workspace、Agent、Session、工具决策都以 Principal 为准。
 *
 * <p>{@code osUid} 是文件隔离用的系统用户：每个 Principal 一个，非 root，
 * 文件系统以它为准而不是以网关进程的 UID 为准（ADR 0001）。
 */
public record Principal(
        String principalId,
        String tenantId,
        PrincipalKind kind,
        String accountId,
        String ownerPrincipalId,
        String displayName,
        int osUid,
        PrincipalStatus status) {

    public Principal {
        DomainChecks.requireText(principalId, "principalId");
        DomainChecks.requireText(tenantId, "tenantId");
        DomainChecks.requirePresent(kind, "kind");
        DomainChecks.requirePresent(status, "status");
        if (kind == PrincipalKind.HUMAN) {
            DomainChecks.requireText(accountId, "human principal 的 accountId");
            if (ownerPrincipalId != null) {
                throw new IllegalArgumentException("human principal 不能有 ownerPrincipalId");
            }
        } else {
            if (accountId != null) {
                throw new IllegalArgumentException("agent principal 不能直接绑定 accountId");
            }
            DomainChecks.requireText(ownerPrincipalId, "agent principal 的 ownerPrincipalId");
        }
        if (osUid <= 0) {
            throw new IllegalArgumentException("osUid 必须是正整数");
        }
    }

    public boolean active() {
        return status == PrincipalStatus.ACTIVE;
    }

    public boolean human() {
        return kind == PrincipalKind.HUMAN;
    }
}
