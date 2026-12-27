package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.SessionModelSelectionStore;
import io.github.grandtheory.moss.domain.ModelSelection;

/** session_model_selections 表；一个 Session 一行。 */
public final class JdbcSessionModelSelectionStore implements SessionModelSelectionStore {

    private final JdbcConnections connections;

    public JdbcSessionModelSelectionStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<ModelSelection> find(String sessionId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT provider_id, model_id, reasoning_effort
                    FROM session_model_selections WHERE session_id = ?
                    """)) {
                statement.setString(1, sessionId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next()
                            ? Optional.of(map(rows))
                            : Optional.empty();
                }
            }
        });
    }

    @Override
    public void save(String sessionId, ModelSelection selection) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO session_model_selections (
                        session_id, provider_id, model_id, reasoning_effort, updated_at)
                    VALUES (?, ?, ?, ?, now())
                    ON CONFLICT (session_id) DO UPDATE SET
                        provider_id = EXCLUDED.provider_id,
                        model_id = EXCLUDED.model_id,
                        reasoning_effort = EXCLUDED.reasoning_effort,
                        updated_at = now()
                    """)) {
                statement.setString(1, sessionId);
                statement.setString(2, selection.providerId());
                statement.setString(3, selection.modelId());
                statement.setString(4, selection.reasoningEffort());
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static ModelSelection map(ResultSet rows) throws SQLException {
        return new ModelSelection(
                rows.getString("provider_id"),
                rows.getString("model_id"),
                rows.getString("reasoning_effort"));
    }
}
