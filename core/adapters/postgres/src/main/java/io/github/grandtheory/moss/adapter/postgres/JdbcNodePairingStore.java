package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.NodePairingStore;
import io.github.grandtheory.moss.domain.NodePairingCode;

public final class JdbcNodePairingStore implements NodePairingStore {

    private static final String COLUMNS = """
            pairing_id, tenant_id, principal_id, workspace_id, code_hash,
            expires_at, used_at, used_node_id, created_at
            """;

    private final JdbcConnections connections;

    public JdbcNodePairingStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public NodePairingCode create(NodePairingCode code) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO node_pairing_codes (
                        pairing_id, tenant_id, principal_id, workspace_id, code_hash,
                        expires_at, used_at, used_node_id, created_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """)) {
                statement.setString(1, code.pairingId());
                statement.setString(2, code.tenantId());
                statement.setString(3, code.principalId());
                statement.setString(4, code.workspaceId());
                statement.setString(5, code.codeHash());
                statement.setTimestamp(6, Timestamp.from(code.expiresAt()));
                statement.setTimestamp(7, ts(code.usedAt()));
                statement.setString(8, code.usedNodeId());
                statement.setTimestamp(9, Timestamp.from(code.createdAt()));
                statement.executeUpdate();
                return code;
            }
        });
    }

    @Override
    public Optional<NodePairingCode> findByCodeHash(String codeHash) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM node_pairing_codes WHERE code_hash = ?")) {
                statement.setString(1, codeHash);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public List<NodePairingCode> listByPrincipal(String tenantId, String principalId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    SELECT """ + COLUMNS + """
                    FROM node_pairing_codes
                    WHERE tenant_id = ? AND principal_id = ?
                    ORDER BY created_at DESC, pairing_id
                    """)) {
                statement.setString(1, tenantId);
                statement.setString(2, principalId);
                try (ResultSet rows = statement.executeQuery()) {
                    List<NodePairingCode> result = new ArrayList<>();
                    while (rows.next()) {
                        result.add(map(rows));
                    }
                    return result;
                }
            }
        });
    }

    @Override
    public void update(NodePairingCode code) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE node_pairing_codes SET expires_at = ?, used_at = ?, used_node_id = ?
                    WHERE pairing_id = ?
                    """)) {
                statement.setTimestamp(1, Timestamp.from(code.expiresAt()));
                statement.setTimestamp(2, ts(code.usedAt()));
                statement.setString(3, code.usedNodeId());
                statement.setString(4, code.pairingId());
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("配对码不存在: " + code.pairingId());
                }
                return null;
            }
        });
    }

    @Override
    public boolean claim(String pairingId, Instant now, String nodeId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE node_pairing_codes
                    SET used_at = ?, used_node_id = ?
                    WHERE pairing_id = ? AND used_at IS NULL AND expires_at > ?
                    """)) {
                statement.setTimestamp(1, Timestamp.from(now));
                statement.setString(2, nodeId);
                statement.setString(3, pairingId);
                statement.setTimestamp(4, Timestamp.from(now));
                return statement.executeUpdate() == 1;
            }
        });
    }

    private static Timestamp ts(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static NodePairingCode map(ResultSet rows) throws SQLException {
        return new NodePairingCode(
                rows.getString("pairing_id"), rows.getString("tenant_id"),
                rows.getString("principal_id"), rows.getString("workspace_id"),
                rows.getString("code_hash"), rows.getTimestamp("expires_at").toInstant(),
                instant(rows.getTimestamp("used_at")), rows.getString("used_node_id"),
                rows.getTimestamp("created_at").toInstant());
    }
}
