package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.ConnectionRegistry;
import io.github.grandtheory.moss.network.service.domain.AgentConnection;
import io.github.grandtheory.moss.network.service.domain.ConnectionState;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcConnectionStore implements ConnectionRegistry {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcConnectionStore(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @Override
    public Opened open(String agentId, String gatewayId, String protocolVersion, Instant now) {
        return transactions.execute(status -> {
            java.util.List<String> activeGateway = jdbc.queryForList("""
                    SELECT gateway_id FROM agent_gateways
                    WHERE gateway_id = ? AND status = 'ACTIVE' AND revoked_at IS NULL FOR SHARE
                    """, String.class, gatewayId);
            if (activeGateway.isEmpty()) {
                throw new NetworkException(NetworkErrorCode.UNAVAILABLE, "gateway not active");
            }
            java.util.List<String> active = jdbc.queryForList("""
                    SELECT agent_id FROM agent_instances
                    WHERE agent_id = ? AND revoked_at IS NULL FOR UPDATE
                    """, String.class, agentId);
            if (active.isEmpty()) {
                throw new NetworkException(NetworkErrorCode.NOT_FOUND, "agent not found or revoked");
            }
            List<AgentConnection> superseded = jdbc.query("""
                    SELECT * FROM agent_connections
                    WHERE agent_id = ? AND state <> 'CLOSED'
                    FOR UPDATE
                    """, (rs, rowNum) -> map(rs), agentId);
            jdbc.update("""
                    UPDATE agent_connections
                    SET state = 'CLOSED', disconnected_at = ?, close_reason = 'SUPERSEDED'
                    WHERE agent_id = ? AND state <> 'CLOSED'
                    """, Timestamp.from(now), agentId);
            Long epoch = jdbc.queryForObject(
                    "SELECT COALESCE(MAX(epoch), 0) + 1 FROM agent_connections WHERE agent_id = ?",
                    Long.class, agentId);
            if (epoch == null || epoch <= 0) {
                throw new IllegalStateException("epoch allocation failed");
            }
            String connectionId = "conn-" + UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO agent_connections
                        (connection_id, agent_id, gateway_id, epoch, state, protocol_version, connected_at)
                    VALUES (?, ?, ?, ?, 'CONNECTED', ?, ?)
                    """, connectionId, agentId, gatewayId, epoch, protocolVersion, Timestamp.from(now));
            return new Opened(connectionId, epoch, now, List.copyOf(superseded));
        });
    }

    @Override
    public boolean close(String connectionId, long epoch, Instant now, String reason) {
        return jdbc.update("""
                UPDATE agent_connections
                SET state = 'CLOSED', disconnected_at = ?, close_reason = ?
                WHERE connection_id = ? AND epoch = ? AND state <> 'CLOSED'
                """, Timestamp.from(now), reason, connectionId, epoch) > 0;
    }

    @Override
    public void closeAllForGateway(String gatewayId, Instant now, String reason) {
        jdbc.update("""
                UPDATE agent_connections
                SET state = 'CLOSED', disconnected_at = ?, close_reason = ?
                WHERE gateway_id = ? AND state <> 'CLOSED'
                """, Timestamp.from(now), reason, gatewayId);
    }

    @Override
    public void closeAllActive(Instant now, String reason) {
        jdbc.update("""
                UPDATE agent_connections
                SET state = 'CLOSED', disconnected_at = ?, close_reason = ?
                WHERE state <> 'CLOSED'
                """, Timestamp.from(now), reason);
    }

    @Override
    public void markGatewayDraining(String gatewayId, Instant now) {
        jdbc.update("""
                UPDATE agent_connections SET state = 'DRAINING'
                WHERE gateway_id = ? AND state = 'CONNECTED'
                """, gatewayId);
    }

    @Override
    public Optional<AgentConnection> current(String agentId) {
        return jdbc.query("""
                SELECT * FROM agent_connections
                WHERE agent_id = ? AND state IN ('CONNECTED', 'DRAINING')
                ORDER BY epoch DESC LIMIT 1
                """, (rs, rowNum) -> map(rs), agentId).stream().findFirst();
    }

    @Override
    public Optional<AgentConnection> findById(String connectionId) {
        return jdbc.query("SELECT * FROM agent_connections WHERE connection_id = ?",
                (rs, rowNum) -> map(rs), connectionId).stream().findFirst();
    }

    @Override
    public List<AgentConnection> listByGateway(String gatewayId) {
        return jdbc.query("""
                SELECT * FROM agent_connections WHERE gateway_id = ?
                ORDER BY connected_at DESC, connection_id
                """, (rs, rowNum) -> map(rs), gatewayId);
    }

    private static AgentConnection map(ResultSet rs) throws SQLException {
        return new AgentConnection(
                rs.getString("connection_id"),
                rs.getString("agent_id"),
                rs.getString("gateway_id"),
                rs.getLong("epoch"),
                ConnectionState.valueOf(rs.getString("state")),
                rs.getString("protocol_version"),
                JdbcAgentDirectory.instant(rs, "connected_at"),
                JdbcAgentDirectory.instant(rs, "disconnected_at"),
                rs.getString("close_reason"));
    }
}
