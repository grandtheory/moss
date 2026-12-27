package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.AuditStore;
import io.github.grandtheory.moss.network.service.domain.AuditDecision;
import io.github.grandtheory.moss.network.service.domain.AuditRecord;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcAuditStore implements AuditStore {
    private final JdbcTemplate jdbc;

    public JdbcAuditStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void append(AuditRecord record) {
        jdbc.update("""
                INSERT INTO agent_audit
                    (occurred_at, action, decision, reason, source_ref, agent_id, gateway_id,
                     command_id, correlation_id, source, remote_addr, request_id, metadata)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb)
                """, JdbcAgentDirectory.ts(record.occurredAt()), record.action(), record.decision().name(),
                record.reason(), record.sourceRef(), record.agentId(), record.gatewayId(),
                record.commandId(), record.correlationId(), record.source(), record.remoteAddr(),
                record.requestId(), JsonCodec.write(record.metadata()));
    }

    @Override
    public List<AuditRecord> list() {
        return jdbc.query("SELECT * FROM agent_audit ORDER BY audit_id DESC",
                (rs, rowNum) -> map(rs));
    }

    private static AuditRecord map(ResultSet rs) throws SQLException {
        return new AuditRecord(
                rs.getLong("audit_id"),
                JdbcAgentDirectory.instant(rs, "occurred_at"),
                rs.getString("action"),
                AuditDecision.valueOf(rs.getString("decision")),
                rs.getString("reason"),
                rs.getString("source_ref"),
                rs.getString("agent_id"),
                rs.getString("gateway_id"),
                rs.getString("command_id"),
                rs.getString("correlation_id"),
                rs.getString("source"),
                rs.getString("remote_addr"),
                rs.getString("request_id"),
                JsonCodec.readMap(rs.getString("metadata")));
    }
}
