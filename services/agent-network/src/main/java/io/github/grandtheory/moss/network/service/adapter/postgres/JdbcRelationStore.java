package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.AgentRelationStore;
import io.github.grandtheory.moss.network.service.domain.AgentRelation;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import io.github.grandtheory.moss.network.service.domain.RelationStatus;
import io.github.grandtheory.moss.network.service.domain.RelationType;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcRelationStore implements AgentRelationStore {
    private final JdbcTemplate jdbc;

    public JdbcRelationStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(AgentRelation relation) {
        try {
            jdbc.update("""
                    INSERT INTO agent_relations
                        (relation_id, relation_type, from_agent_id, to_agent_id, status,
                         attributes, created_at, updated_at, revoked_at)
                    VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?)
                    """, relation.relationId(), relation.relationType().name(), relation.fromAgentId(),
                    relation.toAgentId(), relation.status().name(), JsonCodec.write(relation.attributes()),
                    JdbcAgentDirectory.ts(relation.createdAt()), JdbcAgentDirectory.ts(relation.updatedAt()),
                    JdbcAgentDirectory.ts(relation.revokedAt()));
        } catch (DuplicateKeyException exception) {
            throw new NetworkException(NetworkErrorCode.CONFLICT, "relation already exists");
        }
    }

    @Override
    public void update(AgentRelation relation) {
        jdbc.update("""
                UPDATE agent_relations
                SET status = ?, attributes = ?::jsonb, updated_at = ?, revoked_at = ?
                WHERE relation_id = ?
                """, relation.status().name(), JsonCodec.write(relation.attributes()),
                JdbcAgentDirectory.ts(relation.updatedAt()), JdbcAgentDirectory.ts(relation.revokedAt()),
                relation.relationId());
    }

    @Override
    public Optional<AgentRelation> findById(String relationId) {
        return jdbc.query("SELECT * FROM agent_relations WHERE relation_id = ?",
                (rs, rowNum) -> map(rs), relationId).stream().findFirst();
    }

    @Override
    public List<AgentRelation> list() {
        return jdbc.query("SELECT * FROM agent_relations ORDER BY relation_id",
                (rs, rowNum) -> map(rs));
    }

    @Override
    public List<AgentRelation> listByAgent(String agentId) {
        return jdbc.query("""
                SELECT * FROM agent_relations
                WHERE from_agent_id = ? OR to_agent_id = ?
                ORDER BY relation_id
                """, (rs, rowNum) -> map(rs), agentId, agentId);
    }

    private static AgentRelation map(ResultSet rs) throws SQLException {
        return new AgentRelation(
                rs.getString("relation_id"),
                RelationType.valueOf(rs.getString("relation_type")),
                rs.getString("from_agent_id"),
                rs.getString("to_agent_id"),
                RelationStatus.valueOf(rs.getString("status")),
                JsonCodec.readMap(rs.getString("attributes")),
                JdbcAgentDirectory.instant(rs, "created_at"),
                JdbcAgentDirectory.instant(rs, "updated_at"),
                JdbcAgentDirectory.instant(rs, "revoked_at"));
    }
}
