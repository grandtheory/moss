package io.github.grandtheory.moss.network.service.adapter.postgres;

import io.github.grandtheory.moss.network.service.application.port.CredentialStore;
import io.github.grandtheory.moss.network.service.domain.AgentCredential;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;

public final class JdbcCredentialStore implements CredentialStore {
    private final JdbcTemplate jdbc;

    public JdbcCredentialStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Override
    public void save(AgentCredential credential) {
        jdbc.update("""
                INSERT INTO agent_instance_credentials
                    (credential_id, agent_id, token_hash, issued_at, expires_at, revoked_at, last_used_at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, credential.credentialId(), credential.agentId(),
                credential.tokenHash().getBytes(StandardCharsets.UTF_8),
                JdbcAgentDirectory.ts(credential.issuedAt()), JdbcAgentDirectory.ts(credential.expiresAt()),
                JdbcAgentDirectory.ts(credential.revokedAt()), JdbcAgentDirectory.ts(credential.lastUsedAt()));
    }

    @Override
    public void update(AgentCredential credential) {
        jdbc.update("""
                UPDATE agent_instance_credentials
                SET expires_at = ?, revoked_at = ?
                WHERE credential_id = ?
                """, JdbcAgentDirectory.ts(credential.expiresAt()),
                JdbcAgentDirectory.ts(credential.revokedAt()), credential.credentialId());
    }

    @Override
    public boolean markUsed(String credentialId, java.time.Instant usedAt) {
        int updated = jdbc.update("""
                UPDATE agent_instance_credentials SET last_used_at = ?
                WHERE credential_id = ? AND revoked_at IS NULL
                  AND (expires_at IS NULL OR expires_at > ?)
                """, JdbcAgentDirectory.ts(usedAt), credentialId, JdbcAgentDirectory.ts(usedAt));
        return updated == 1;
    }

    @Override
    public Optional<AgentCredential> findById(String credentialId) {
        return jdbc.query("SELECT * FROM agent_instance_credentials WHERE credential_id = ?",
                (rs, rowNum) -> map(rs), credentialId).stream().findFirst();
    }

    @Override
    public Optional<AgentCredential> findByTokenHash(String tokenHash) {
        return jdbc.query("SELECT * FROM agent_instance_credentials WHERE token_hash = ?",
                (rs, rowNum) -> map(rs), tokenHash.getBytes(StandardCharsets.UTF_8)).stream().findFirst();
    }

    @Override
    public List<AgentCredential> listByAgent(String agentId) {
        return jdbc.query("SELECT * FROM agent_instance_credentials WHERE agent_id = ? ORDER BY issued_at",
                (rs, rowNum) -> map(rs), agentId);
    }

    private static AgentCredential map(ResultSet rs) throws SQLException {
        return new AgentCredential(
                rs.getString("credential_id"),
                rs.getString("agent_id"),
                new String(rs.getBytes("token_hash"), StandardCharsets.UTF_8),
                JdbcAgentDirectory.instant(rs, "issued_at"),
                JdbcAgentDirectory.instant(rs, "expires_at"),
                JdbcAgentDirectory.instant(rs, "revoked_at"),
                JdbcAgentDirectory.instant(rs, "last_used_at"));
    }
}
