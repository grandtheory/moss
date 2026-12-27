package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.application.audit.WebTurn;
import io.github.grandtheory.moss.application.port.WebTurnStore;

/** PG 的 Web turn 审计。 */
public final class JdbcWebTurnStore implements WebTurnStore {

    private final JdbcConnections connections;

    public JdbcWebTurnStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public void authorized(WebTurn turn) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "INSERT INTO web_turns (turn_id, session_id, tenant_id, principal_id, "
                            + "workspace_id, agent_id, dsh_turn, status, authorized_at) "
                            + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?) "
                            + "ON CONFLICT (session_id, dsh_turn) DO NOTHING")) {
                statement.setString(1, turn.turnId());
                statement.setString(2, turn.sessionId());
                statement.setString(3, turn.tenantId());
                statement.setString(4, turn.principalId());
                statement.setString(5, turn.workspaceId());
                statement.setString(6, turn.agentId());
                statement.setLong(7, turn.dshTurn());
                statement.setString(8, turn.status());
                statement.setTimestamp(9, Timestamp.from(turn.authorizedAt()));
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void ended(String turnId, String status, Instant at) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE web_turns SET status = ?, ended_at = ? WHERE turn_id = ?")) {
                statement.setString(1, status);
                statement.setTimestamp(2, Timestamp.from(at));
                statement.setString(3, turnId);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public void endedBySessionTurn(
            String sessionId, long dshTurn, String status, Instant at) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE web_turns SET status = ?, ended_at = ? "
                            + "WHERE session_id = ? AND dsh_turn = ?")) {
                statement.setString(1, status);
                statement.setTimestamp(2, Timestamp.from(at));
                statement.setString(3, sessionId);
                statement.setLong(4, dshTurn);
                statement.executeUpdate();
                return null;
            }
        });
    }

    @Override
    public Optional<WebTurn> find(String turnId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT turn_id, session_id, tenant_id, principal_id, workspace_id, "
                            + "agent_id, dsh_turn, status, authorized_at, ended_at "
                            + "FROM web_turns WHERE turn_id = ?")) {
                statement.setString(1, turnId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        return Optional.empty();
                    }
                    Timestamp ended = rows.getTimestamp(10);
                    return Optional.of(new WebTurn(
                            rows.getString(1), rows.getString(2), rows.getString(3),
                            rows.getString(4), rows.getString(5), rows.getString(6),
                            rows.getLong(7), rows.getString(8),
                            rows.getTimestamp(9).toInstant(),
                            ended == null ? null : ended.toInstant()));
                }
            }
        });
    }
}
