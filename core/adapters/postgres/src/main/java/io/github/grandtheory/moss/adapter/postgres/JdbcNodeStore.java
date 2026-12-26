package io.github.grandtheory.moss.adapter.postgres;

import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

import io.github.grandtheory.moss.application.port.NodeStore;
import io.github.grandtheory.moss.domain.Node;

public final class JdbcNodeStore implements NodeStore {

    private static final String COLUMNS = """
            node_id, node_name, node_token_hash, agent_version, protocol_version,
            dsh_version, moss_home, capabilities, created_at, last_seen_at, revoked_at
            """;

    private final JdbcConnections connections;

    public JdbcNodeStore(JdbcConnections connections) {
        this.connections = connections;
    }

    @Override
    public Node create(Node node) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO nodes (
                        node_id, node_name, node_token_hash, agent_version, protocol_version,
                        dsh_version, moss_home, capabilities, created_at, last_seen_at, revoked_at)
                    VALUES (?, ?, ?, ?, ?, ?, ?, CAST(? AS jsonb), ?, ?, ?)
                    """)) {
                statement.setString(1, node.nodeId());
                statement.setString(2, node.nodeName());
                statement.setString(3, node.tokenHash());
                statement.setString(4, node.agentVersion());
                statement.setString(5, node.protocolVersion());
                statement.setString(6, node.dshVersion());
                statement.setString(7, node.mossHome());
                statement.setString(8, node.capabilitiesJson());
                statement.setTimestamp(9, Timestamp.from(node.createdAt()));
                statement.setTimestamp(10, timestamp(node.lastSeenAt()));
                statement.setTimestamp(11, timestamp(node.revokedAt()));
                statement.executeUpdate();
                return node;
            }
        });
    }

    @Override
    public Optional<Node> find(String nodeId) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM nodes WHERE node_id = ?")) {
                statement.setString(1, nodeId);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public Optional<Node> findByTokenHash(String tokenHash) {
        return connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement(
                    "SELECT " + COLUMNS + " FROM nodes WHERE node_token_hash = ?")) {
                statement.setString(1, tokenHash);
                try (ResultSet rows = statement.executeQuery()) {
                    return rows.next() ? Optional.of(map(rows)) : Optional.empty();
                }
            }
        });
    }

    @Override
    public void update(Node node) {
        connections.with(connection -> {
            try (PreparedStatement statement = connection.prepareStatement("""
                    UPDATE nodes SET node_name = ?, node_token_hash = ?, agent_version = ?,
                        protocol_version = ?, dsh_version = ?, moss_home = ?,
                        capabilities = CAST(? AS jsonb), last_seen_at = ?, revoked_at = ?
                    WHERE node_id = ?
                    """)) {
                statement.setString(1, node.nodeName());
                statement.setString(2, node.tokenHash());
                statement.setString(3, node.agentVersion());
                statement.setString(4, node.protocolVersion());
                statement.setString(5, node.dshVersion());
                statement.setString(6, node.mossHome());
                statement.setString(7, node.capabilitiesJson());
                statement.setTimestamp(8, timestamp(node.lastSeenAt()));
                statement.setTimestamp(9, timestamp(node.revokedAt()));
                statement.setString(10, node.nodeId());
                if (statement.executeUpdate() != 1) {
                    throw new IllegalStateException("Node 不存在: " + node.nodeId());
                }
                return null;
            }
        });
    }

    private static Timestamp timestamp(Instant value) {
        return value == null ? null : Timestamp.from(value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    private static Node map(ResultSet rows) throws SQLException {
        return new Node(
                rows.getString("node_id"),
                rows.getString("node_name"),
                rows.getString("node_token_hash"),
                rows.getString("agent_version"),
                rows.getString("protocol_version"),
                rows.getString("dsh_version"),
                rows.getString("moss_home"),
                rows.getString("capabilities"),
                rows.getTimestamp("created_at").toInstant(),
                instant(rows.getTimestamp("last_seen_at")),
                instant(rows.getTimestamp("revoked_at")));
    }
}
