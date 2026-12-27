package io.github.grandtheory.moss.domain;

import java.time.Instant;

/** 已注册的本地节点；一个节点通过 {@link NodeBinding} 绑定一个 Principal × Workspace。 */
public record Node(
        String nodeId,
        String nodeName,
        String tokenHash,
        String agentVersion,
        String protocolVersion,
        String dshVersion,
        String mossHome,
        String capabilitiesJson,
        Instant createdAt,
        Instant lastSeenAt,
        Instant revokedAt) {

    public Node {
        DomainChecks.requireId(nodeId, "nodeId");
        DomainChecks.requireText(nodeName, "nodeName");
        DomainChecks.requireText(tokenHash, "tokenHash");
        DomainChecks.requireText(agentVersion, "agentVersion");
        DomainChecks.requireText(protocolVersion, "protocolVersion");
        DomainChecks.requireText(dshVersion, "dshVersion");
        DomainChecks.requireText(mossHome, "mossHome");
        if (!mossHome.startsWith("/") || mossHome.indexOf('\0') >= 0) {
            throw new IllegalArgumentException("mossHome 必须是绝对路径");
        }
        if (nodeName.codePointCount(0, nodeName.length()) > 100) {
            throw new IllegalArgumentException("nodeName 最多 100 字符");
        }
        if (capabilitiesJson == null || capabilitiesJson.isBlank()) {
            capabilitiesJson = "{}";
        }
        DomainChecks.requirePresent(createdAt, "createdAt");
    }

    public boolean revoked() {
        return revokedAt != null;
    }

    public Node withSeen(Instant at) {
        return new Node(nodeId, nodeName, tokenHash, agentVersion, protocolVersion, dshVersion,
                mossHome, capabilitiesJson, createdAt, at, revokedAt);
    }

    public Node withVersions(String agentVersion, String protocolVersion, String dshVersion,
                             String mossHome, String capabilitiesJson) {
        return new Node(nodeId, nodeName, tokenHash, agentVersion, protocolVersion, dshVersion,
                mossHome, capabilitiesJson, createdAt, lastSeenAt, revokedAt);
    }

    public Node revoke(Instant at) {
        return revoked() ? this : new Node(nodeId, nodeName, tokenHash, agentVersion,
                protocolVersion, dshVersion, mossHome, capabilitiesJson, createdAt,
                lastSeenAt, at);
    }
}
