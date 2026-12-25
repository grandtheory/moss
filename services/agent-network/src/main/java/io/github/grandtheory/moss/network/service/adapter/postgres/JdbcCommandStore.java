package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.CommandStore;
import io.github.grandtheory.moss.network.service.domain.AgentCommand;
import io.github.grandtheory.moss.network.service.domain.CommandStatus;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.stream.Collectors;
import io.github.grandtheory.moss.network.service.domain.NetworkErrorCode;
import io.github.grandtheory.moss.network.service.domain.NetworkException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;

public final class JdbcCommandStore implements CommandStore {
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;

    public JdbcCommandStore(JdbcTemplate jdbc, TransactionTemplate transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    @Override
    public void save(AgentCommand command) {
        try {
            jdbc.update("""
                    INSERT INTO agent_commands
                        (command_id, correlation_id, idempotency_key, source_ref, source_agent_id,
                         target_agent_id, operation, request_hash, status, error_code, result_ref,
                         attempts, connection_id, epoch, created_at, routed_at, acked_at, completed_at,
                         deadline_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, command.commandId(), command.correlationId(), command.idempotencyKey(),
                    command.sourceRef(), command.sourceAgentId(), command.targetAgentId(), command.operation(),
                    command.requestHash(), command.status().name(), command.errorCode(), command.resultRef(),
                    command.attempts(), command.connectionId(), command.epoch(),
                    JdbcAgentDirectory.ts(command.createdAt()), JdbcAgentDirectory.ts(command.routedAt()),
                    JdbcAgentDirectory.ts(command.ackedAt()), JdbcAgentDirectory.ts(command.completedAt()),
                    JdbcAgentDirectory.ts(command.deadlineAt()));
        } catch (DuplicateKeyException exception) {
            throw new NetworkException(NetworkErrorCode.CONFLICT, "duplicate command or idempotency key");
        }
    }

    @Override
    public boolean update(AgentCommand command) {
        int updated = jdbc.update("""
                UPDATE agent_commands
                SET status = ?, error_code = ?, result_ref = ?, attempts = ?, connection_id = ?,
                    epoch = ?, routed_at = ?, acked_at = ?, completed_at = ?
                WHERE command_id = ? AND status NOT IN ('SUCCEEDED', 'FAILED', 'UNKNOWN')
                """, command.status().name(), command.errorCode(), command.resultRef(), command.attempts(),
                command.connectionId(), command.epoch(), JdbcAgentDirectory.ts(command.routedAt()),
                JdbcAgentDirectory.ts(command.ackedAt()), JdbcAgentDirectory.ts(command.completedAt()),
                command.commandId());
        return updated > 0;
    }

    @Override
    public Optional<AgentCommand> findById(String commandId) {
        return jdbc.query("SELECT * FROM agent_commands WHERE command_id = ?",
                (rs, rowNum) -> map(rs), commandId).stream().findFirst();
    }

    @Override
    public Optional<AgentCommand> findIdempotent(String sourceRef, String targetAgentId, String idempotencyKey) {
        return jdbc.query("""
                SELECT * FROM agent_commands
                WHERE source_ref = ? AND target_agent_id = ? AND idempotency_key = ?
                """, (rs, rowNum) -> map(rs), sourceRef, targetAgentId, idempotencyKey).stream().findFirst();
    }

    @Override
    public List<AgentCommand> findByIds(Collection<String> commandIds) {
        if (commandIds == null || commandIds.isEmpty()) {
            return List.of();
        }
        String placeholders = commandIds.stream().map(id -> "?").collect(Collectors.joining(","));
        List<Object> args = new ArrayList<>(commandIds);
        return jdbc.query("SELECT * FROM agent_commands WHERE command_id IN (" + placeholders
                + ") ORDER BY created_at, command_id", (rs, rowNum) -> map(rs), args.toArray());
    }

    @Override
    public List<String> completeAll(Collection<String> commandIds, CommandStatus terminal, String resultRef,
                                    String errorCode, Instant completedAt) {
        if (commandIds == null || commandIds.isEmpty()) {
            return List.of();
        }
        if (!terminal.terminal()) {
            throw new IllegalArgumentException("terminal status required");
        }
        List<String> transitioned = transactions.execute(status -> {
            List<String> ids = new ArrayList<>();
            for (String commandId : commandIds) {
                int updated = jdbc.update("""
                        UPDATE agent_commands
                        SET status = ?, result_ref = COALESCE(?, result_ref),
                            error_code = COALESCE(?, error_code), completed_at = ?
                        WHERE command_id = ? AND status NOT IN ('SUCCEEDED', 'FAILED', 'UNKNOWN')
                        """, terminal.name(), resultRef, errorCode, Timestamp.from(completedAt), commandId);
                if (updated > 0) {
                    ids.add(commandId);
                }
            }
            return ids;
        });
        return transitioned == null ? List.of() : transitioned;
    }

    @Override
    public List<AgentCommand> findExpired(Instant now) {
        return jdbc.query("""
                SELECT * FROM agent_commands
                WHERE status NOT IN ('SUCCEEDED', 'FAILED', 'UNKNOWN')
                  AND deadline_at IS NOT NULL AND deadline_at <= ?
                ORDER BY created_at, command_id
                """, (rs, rowNum) -> map(rs), Timestamp.from(now));
    }

    @Override
    public List<AgentCommand> list() {
        return jdbc.query("SELECT * FROM agent_commands ORDER BY created_at, command_id",
                (rs, rowNum) -> map(rs));
    }

    private static AgentCommand map(ResultSet rs) throws SQLException {
        long epochValue = rs.getLong("epoch");
        Long epoch = rs.wasNull() ? null : epochValue;
        return new AgentCommand(
                rs.getString("command_id"),
                rs.getString("correlation_id"),
                rs.getString("idempotency_key"),
                rs.getString("source_ref"),
                rs.getString("source_agent_id"),
                rs.getString("target_agent_id"),
                rs.getString("operation"),
                rs.getString("request_hash"),
                CommandStatus.valueOf(rs.getString("status")),
                rs.getString("error_code"),
                rs.getString("result_ref"),
                rs.getInt("attempts"),
                rs.getString("connection_id"),
                epoch,
                JdbcAgentDirectory.instant(rs, "created_at"),
                JdbcAgentDirectory.instant(rs, "routed_at"),
                JdbcAgentDirectory.instant(rs, "acked_at"),
                JdbcAgentDirectory.instant(rs, "completed_at"),
                JdbcAgentDirectory.instant(rs, "deadline_at"));
    }
}
