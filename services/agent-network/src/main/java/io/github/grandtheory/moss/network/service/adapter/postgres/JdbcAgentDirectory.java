package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.AgentDirectory;
import io.github.grandtheory.moss.network.service.domain.AgentInstance;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcAgentDirectory implements AgentDirectory {
    private final JdbcTemplate jdbc;

    public JdbcAgentDirectory(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void register(AgentInstance instance) {
        try {
            jdbc.update("""
                    INSERT INTO agent_instances (agent_id, agent_type, runtime_ref, display_name,
                        description, instructions, protocol_version, catalog_version,
                        capability_summary, listed, registered_at, updated_at, revoked_at, metadata)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb)
                    """, instance.agentId(), instance.agentType(), instance.runtimeRef(),
                    instance.displayName(), instance.description(), instance.instructions(),
                    instance.protocolVersion(), instance.catalogVersion(),
                    JsonCodec.write(instance.capabilitySummary()), instance.listed(),
                    ts(instance.registeredAt()), ts(instance.updatedAt()), ts(instance.revokedAt()),
                    JsonCodec.write(instance.metadata()));
        } catch (DuplicateKeyException exception) {
            throw new io.github.grandtheory.moss.network.service.domain.NetworkException(
                    io.github.grandtheory.moss.network.service.domain.NetworkErrorCode.CONFLICT,
                    "agent already registered");
        }
    }

    @Override
    public void update(AgentInstance instance) {
        jdbc.update("""
                UPDATE agent_instances SET agent_type = ?, runtime_ref = ?, display_name = ?,
                    description = ?, instructions = ?, protocol_version = ?, catalog_version = ?,
                    capability_summary = ?::jsonb, listed = ?, updated_at = ?, metadata = ?::jsonb
                WHERE agent_id = ? AND revoked_at IS NULL
                """, instance.agentType(), instance.runtimeRef(), instance.displayName(),
                instance.description(), instance.instructions(),
                instance.protocolVersion(), instance.catalogVersion(),
                JsonCodec.write(instance.capabilitySummary()), instance.listed(),
                ts(instance.updatedAt()), JsonCodec.write(instance.metadata()), instance.agentId());
    }

    @Override
    public void revoke(String agentId, Instant revokedAt) {
        jdbc.update("""
                UPDATE agent_instances SET revoked_at = ?, updated_at = ?
                WHERE agent_id = ? AND revoked_at IS NULL
                """, ts(revokedAt), ts(revokedAt), agentId);
    }

    @Override
    public void updateHello(String agentId, String agentType, String runtimeRef, String displayName,
                            String description, String instructions,
                            String protocolVersion, String catalogVersion,
                            Map<String, Object> capabilitySummary, Map<String, Object> metadata,
                            Instant updatedAt) {
        description = normalizeProfile(description);
        instructions = normalizeProfile(instructions);
        jdbc.update("""
                UPDATE agent_instances SET
                    agent_type = COALESCE(?, agent_type),
                    runtime_ref = COALESCE(?, runtime_ref),
                    display_name = COALESCE(?, display_name),
                    description = COALESCE(?, description),
                    instructions = COALESCE(?, instructions),
                    protocol_version = COALESCE(?, protocol_version),
                    catalog_version = COALESCE(?, catalog_version),
                    capability_summary = COALESCE(?::jsonb, capability_summary),
                    metadata = COALESCE(?::jsonb, metadata),
                    updated_at = ?
                WHERE agent_id = ? AND revoked_at IS NULL
                """, agentType, runtimeRef, displayName, description, instructions,
                protocolVersion, catalogVersion,
                capabilitySummary == null ? null : JsonCodec.write(capabilitySummary),
                metadata == null ? null : JsonCodec.write(metadata), ts(updatedAt), agentId);
    }

    @Override
    public void setListed(String agentId, boolean listed, Instant updatedAt) {
        jdbc.update("""
                UPDATE agent_instances SET listed = ?, updated_at = ?
                WHERE agent_id = ? AND revoked_at IS NULL
                """, listed, ts(updatedAt), agentId);
    }

    @Override
    public Optional<AgentInstance> find(String agentId) {
        List<AgentInstance> rows = jdbc.query(
                "SELECT * FROM agent_instances WHERE agent_id = ?", (rs, rowNum) -> map(rs), agentId);
        return rows.stream().findFirst();
    }

    @Override
    public List<AgentInstance> list() {
        return jdbc.query("SELECT * FROM agent_instances ORDER BY agent_id", (rs, rowNum) -> map(rs));
    }

    private static String normalizeProfile(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static AgentInstance map(ResultSet rs) throws SQLException {
        return new AgentInstance(
                rs.getString("agent_id"),
                rs.getString("agent_type"),
                rs.getString("runtime_ref"),
                rs.getString("display_name"),
                rs.getString("description"),
                rs.getString("instructions"),
                rs.getString("protocol_version"),
                rs.getString("catalog_version"),
                JsonCodec.readMap(rs.getString("capability_summary")),
                rs.getBoolean("listed"),
                instant(rs, "registered_at"),
                instant(rs, "updated_at"),
                instant(rs, "revoked_at"),
                JsonCodec.readMap(rs.getString("metadata")));
    }

    static Timestamp ts(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
