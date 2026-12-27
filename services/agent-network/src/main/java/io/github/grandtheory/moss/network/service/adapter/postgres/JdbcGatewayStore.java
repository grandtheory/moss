package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.GatewayStore;
import io.github.grandtheory.moss.network.service.domain.AgentGateway;
import io.github.grandtheory.moss.network.service.domain.GatewayStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcGatewayStore implements GatewayStore {
    private final JdbcTemplate jdbc;

    public JdbcGatewayStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(AgentGateway gateway) {
        jdbc.update("""
                INSERT INTO agent_gateways
                    (gateway_id, protocol_version, endpoint, capabilities, status,
                     registered_at, updated_at, revoked_at, metadata)
                VALUES (?, ?, ?, ?::jsonb, ?, ?, ?, ?, ?::jsonb)
                """, gateway.gatewayId(), gateway.protocolVersion(), gateway.endpoint(),
                JsonCodec.write(gateway.capabilities()), gateway.status().name(),
                JdbcAgentDirectory.ts(gateway.registeredAt()), JdbcAgentDirectory.ts(gateway.updatedAt()),
                JdbcAgentDirectory.ts(gateway.revokedAt()), JsonCodec.write(gateway.metadata()));
    }

    @Override
    public void update(AgentGateway gateway) {
        jdbc.update("""
                UPDATE agent_gateways SET protocol_version = ?, endpoint = ?, capabilities = ?::jsonb,
                    status = ?, updated_at = ?, revoked_at = ?, metadata = ?::jsonb
                WHERE gateway_id = ?
                """, gateway.protocolVersion(), gateway.endpoint(), JsonCodec.write(gateway.capabilities()),
                gateway.status().name(), JdbcAgentDirectory.ts(gateway.updatedAt()),
                JdbcAgentDirectory.ts(gateway.revokedAt()), JsonCodec.write(gateway.metadata()),
                gateway.gatewayId());
    }

    @Override
    public Optional<AgentGateway> find(String gatewayId) {
        return jdbc.query("SELECT * FROM agent_gateways WHERE gateway_id = ?",
                (rs, rowNum) -> map(rs), gatewayId).stream().findFirst();
    }

    @Override
    public List<AgentGateway> list() {
        return jdbc.query("SELECT * FROM agent_gateways ORDER BY gateway_id", (rs, rowNum) -> map(rs));
    }

    private static AgentGateway map(ResultSet rs) throws SQLException {
        return new AgentGateway(
                rs.getString("gateway_id"),
                rs.getString("protocol_version"),
                rs.getString("endpoint"),
                JsonCodec.readMap(rs.getString("capabilities")),
                GatewayStatus.valueOf(rs.getString("status")),
                JdbcAgentDirectory.instant(rs, "registered_at"),
                JdbcAgentDirectory.instant(rs, "updated_at"),
                JdbcAgentDirectory.instant(rs, "revoked_at"),
                JsonCodec.readMap(rs.getString("metadata")));
    }
}
