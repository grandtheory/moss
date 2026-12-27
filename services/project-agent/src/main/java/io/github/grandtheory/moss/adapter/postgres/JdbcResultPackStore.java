package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.ResultPackStore;
import io.github.grandtheory.moss.domain.ResultPack;

/** result_packs 表的 JDBC 实现；session_id 唯一，重复写覆盖内容。 */
public final class JdbcResultPackStore implements ResultPackStore {

    private static final String COLUMNS = """
            result_id, tenant_id, principal_id, task_id, session_id, summary,
            artifacts, evidence, open_questions, next_steps, created_at
            """;

    private final JdbcConnections connections;

    public JdbcResultPackStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public ResultPack save(ResultPack pack) {
        return connections.inTransaction(() -> {
            connections.with(connection -> {
                try (var statement = connection.prepareStatement("""
                        INSERT INTO result_packs (
                            result_id, tenant_id, principal_id, task_id, session_id,
                            summary, artifacts, evidence, open_questions, next_steps, created_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?::jsonb, ?)
                        ON CONFLICT (session_id) DO UPDATE SET
                            summary = EXCLUDED.summary,
                            artifacts = EXCLUDED.artifacts,
                            evidence = EXCLUDED.evidence,
                            open_questions = EXCLUDED.open_questions,
                            next_steps = EXCLUDED.next_steps,
                            created_at = EXCLUDED.created_at
                        """)) {
                    statement.setString(1, pack.resultId());
                    statement.setString(2, pack.tenantId());
                    statement.setString(3, pack.principalId());
                    statement.setString(4, pack.taskId());
                    statement.setString(5, pack.sessionId());
                    statement.setString(6, pack.summary());
                    statement.setString(7, pack.artifacts());
                    statement.setString(8, pack.evidence());
                    statement.setString(9, pack.openQuestions());
                    statement.setString(10, pack.nextSteps());
                    statement.setTimestamp(11, Timestamp.from(pack.createdAt()));
                    statement.executeUpdate();
                    return null;
                }
            });
            return findBySession(pack.sessionId()).orElse(pack);
        });
    }

    @Override
    public Optional<ResultPack> findBySession(String sessionId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM result_packs WHERE session_id = ?")) {
                statement.setString(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<ResultPack> listByTask(String taskId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM result_packs
                    WHERE task_id = ?
                    ORDER BY created_at DESC, result_id
                    """)) {
                statement.setString(1, taskId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<ResultPack> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    private static ResultPack map(ResultSet rows) throws SQLException {
        return new ResultPack(
                rows.getString("result_id"),
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                rows.getString("task_id"),
                rows.getString("session_id"),
                rows.getString("summary"),
                rows.getString("artifacts"),
                rows.getString("evidence"),
                rows.getString("open_questions"),
                rows.getString("next_steps"),
                rows.getTimestamp("created_at").toInstant());
    }
}
