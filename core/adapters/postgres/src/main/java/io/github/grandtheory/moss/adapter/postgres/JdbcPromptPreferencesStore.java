package io.github.grandtheory.moss.adapter.postgres;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.PromptPreferencesStore;
import io.github.grandtheory.moss.domain.FormattingStyle;
import io.github.grandtheory.moss.domain.PromptLanguage;
import io.github.grandtheory.moss.domain.PromptPreferences;
import io.github.grandtheory.moss.domain.ResponseStyle;

/** principal_prompt_preferences 的 JDBC 实现；一行一个 Principal。 */
public final class JdbcPromptPreferencesStore implements PromptPreferencesStore {

    private static final String COLUMNS = """
            tenant_id, principal_id, response_style, language, formatting,
            instructions, common_prompt, main_prompt, worker_prompt, subagent_prompt,
            updated_at
            """;

    private final JdbcConnections connections;

    public JdbcPromptPreferencesStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Optional<PromptPreferences> find(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    SELECT
                    """ + COLUMNS + """
                    FROM principal_prompt_preferences
                    WHERE tenant_id = ? AND principal_id = ?
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void save(PromptPreferences value) {
        connections.with(connection -> {
            try (var statement = connection.prepareStatement("""
                    INSERT INTO principal_prompt_preferences (
                        tenant_id, principal_id, response_style, language, formatting,
                        instructions, common_prompt, main_prompt, worker_prompt,
                        subagent_prompt, updated_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    ON CONFLICT (tenant_id, principal_id) DO UPDATE SET
                        response_style = EXCLUDED.response_style,
                        language = EXCLUDED.language,
                        formatting = EXCLUDED.formatting,
                        instructions = EXCLUDED.instructions,
                        common_prompt = EXCLUDED.common_prompt,
                        main_prompt = EXCLUDED.main_prompt,
                        worker_prompt = EXCLUDED.worker_prompt,
                        subagent_prompt = EXCLUDED.subagent_prompt,
                        updated_at = EXCLUDED.updated_at
                    """)) {
                statement.setString(1, value.tenantId());
                statement.setString(2, value.principalId());
                statement.setString(3, value.responseStyle().name());
                statement.setString(4, value.language().name());
                statement.setString(5, value.formatting().name());
                statement.setString(6, value.instructions());
                statement.setString(7, value.commonPrompt());
                statement.setString(8, value.mainPrompt());
                statement.setString(9, value.workerPrompt());
                statement.setString(10, value.subagentPrompt());
                statement.setTimestamp(11, Timestamp.from(value.updatedAt()));
                statement.executeUpdate();
                return null;
            }
        });
    }

    private static PromptPreferences map(ResultSet rows) throws SQLException {
        return new PromptPreferences(
                rows.getString("tenant_id"),
                rows.getString("principal_id"),
                ResponseStyle.valueOf(rows.getString("response_style")),
                PromptLanguage.valueOf(rows.getString("language")),
                FormattingStyle.valueOf(rows.getString("formatting")),
                rows.getString("instructions"),
                rows.getString("common_prompt"),
                rows.getString("main_prompt"),
                rows.getString("worker_prompt"),
                rows.getString("subagent_prompt"),
                rows.getTimestamp("updated_at").toInstant());
    }
}
