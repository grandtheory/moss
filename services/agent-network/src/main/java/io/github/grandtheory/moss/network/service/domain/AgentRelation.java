package io.github.grandtheory.moss.network.service.domain;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

public record AgentRelation(
        String relationId,
        RelationType relationType,
        String fromAgentId,
        String toAgentId,
        RelationStatus status,
        Map<String, Object> attributes,
        Instant createdAt,
        Instant updatedAt,
        Instant revokedAt) {

    public AgentRelation {
        relationId = Checks.text(relationId, "relationId");
        relationType = Checks.present(relationType, "relationType");
        fromAgentId = Checks.text(fromAgentId, "fromAgentId");
        toAgentId = Checks.text(toAgentId, "toAgentId");
        if (fromAgentId.equals(toAgentId)) {
            throw new NetworkException(NetworkErrorCode.VALIDATION, "relation endpoints must differ");
        }
        status = status == null ? RelationStatus.ACTIVE : status;
        attributes = Checks.immutableMap(attributes);
        createdAt = createdAt == null ? Instant.EPOCH : createdAt;
        updatedAt = updatedAt == null ? createdAt : updatedAt;
    }

    public boolean active() {
        return status == RelationStatus.ACTIVE;
    }

    public AgentRelation withStatus(RelationStatus next, Instant at) {
        return new AgentRelation(relationId, relationType, fromAgentId, toAgentId, next,
                attributes, createdAt, at, next == RelationStatus.REVOKED ? at : revokedAt);
    }
}
